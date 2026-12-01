/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.ai.ActiveNavigations;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.junit.jupiter.api.Test;

/**
 * The rule that decides which thread a path recompute runs on.
 *
 * <h2>Why this is the part under test</h2>
 * Everything else in {@code ActiveNavigations} is bookkeeping — a map gains and loses entries. This
 * is the part that decides whether a write lands on the thread that owns the mob or on the one that
 * happened to place a block, and getting it wrong reproduces exactly the defect the feature exists
 * to remove, silently and only under parallelism.
 *
 * <h2>The counter-check</h2>
 * Each case was run against the previous behaviour first, which is "handle everything locally,
 * never post". {@link #postsWhatTheClaimDoesNotCover()} and
 * {@link #groupsForeignItemsByOwningRegion()} fail against it, which is what makes them worth
 * having; the cases that expect local handling pass against it, and are here to pin down that the
 * routing has not become over-eager in the other direction — posting work the caller could have
 * done is not a correctness bug but it moves it a tick later for no reason.
 */
public class ActiveNavigationRoutingTest {
    private static final ResourceKey<Level> DIMENSION = ResourceKey.create(
            Registries.DIMENSION, ResourceLocation.fromNamespaceAndPath("tessera", "routing_test"));

    /**
     * Two regions far enough apart to stay distinct. Regions merge within one section of each other
     * and a section is 8 chunks, so anything closer than 256 blocks would be a single region and the
     * test would be measuring nothing — the same trap every stress run in this project has hit.
     */
    private static ThreadedRegionizer twoDistantRegions() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(DIMENSION);
        regionizer.addChunk(0, 0);
        regionizer.addChunk(200, 200);
        assertThat(regionizer.regionCount())
                .as("the fixture must produce two regions, or nothing below is being tested")
                .isEqualTo(2);
        return regionizer;
    }

    @Test
    void keepsWhatTheClaimCovers() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        Region near = regionizer.adopt(0, 0, "test");

        Result<String> sink = new Result<>();
        Result<String> result = onTickThreadHolding(near, context -> {
            sink.local = ActiveNavigations.route(
                    List.of("a", "b"), Arrays.asList(near, near), context, item -> true, sink::post);
            return sink;
        });

        assertThat(result.local).containsExactly("a", "b");
        assertThat(result.posted).isEmpty();
    }

    @Test
    void postsWhatTheClaimDoesNotCover() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        Region near = regionizer.adopt(0, 0, "test");
        Region far = regionizer.adopt(200, 200, "test");

        Result<String> sink = new Result<>();
        Result<String> result = onTickThreadHolding(near, context -> {
            sink.local = ActiveNavigations.route(
                    List.of("mine", "theirs"), Arrays.asList(near, far), context, item -> true, sink::post);
            return sink;
        });

        assertThat(result.local)
                .as("only the item this thread's claim covers may be handled here")
                .containsExactly("mine");
        assertThat(result.posted).containsOnlyKeys(far);
        assertThat(result.posted.get(far)).containsExactly("theirs");
    }

    @Test
    void groupsForeignItemsByOwningRegion() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        regionizer.addChunk(-400, -400);
        Region near = regionizer.adopt(0, 0, "test");
        Region far = regionizer.adopt(200, 200, "test");
        Region further = regionizer.adopt(-400, -400, "test");

        Result<String> sink = new Result<>();
        Result<String> result = onTickThreadHolding(near, context -> {
            sink.local = ActiveNavigations.route(
                    List.of("f1", "f2", "g1"), Arrays.asList(far, far, further), context, item -> true, sink::post);
            return sink;
        });

        assertThat(result.local).isEmpty();
        // One message per region, not one per item: a block update near a thousand pathing mobs
        // spread over three regions costs three messages.
        assertThat(result.posted).hasSize(2);
        assertThat(result.posted.get(far)).containsExactly("f1", "f2");
        assertThat(result.posted.get(further)).containsExactly("g1");
    }

    @Test
    void handlesEverythingLocallyOutsideARegionTick() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        Region far = regionizer.adopt(200, 200, "test");

        // A command, a mod thread, worldgen: no claim is held, so there is no narrower thread to
        // defer to and vanilla's behaviour — do it here, now — is the correct one.
        Result<String> sink = new Result<>();
        sink.local = ActiveNavigations.route(List.of("x"), Arrays.asList(far), null, item -> true, sink::post);

        assertThat(sink.local).containsExactly("x");
        assertThat(sink.posted).isEmpty();
    }

    @Test
    void handlesUnattributableItemsLocally() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        Region near = regionizer.adopt(0, 0, "test");

        Result<String> sink = new Result<>();
        Result<String> result = onTickThreadHolding(near, context -> {
            sink.local = ActiveNavigations.route(
                    List.of("nowhere"), java.util.Collections.singletonList(null), context, item -> true, sink::post);
            return sink;
        });

        assertThat(result.local).containsExactly("nowhere");
        assertThat(result.posted).isEmpty();
    }

    @Test
    void aLevelWideClaimCoversEveryRegion() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        Region far = regionizer.adopt(200, 200, "test");

        // Claims nest by containment, so the level-wide claim held between region ticks covers
        // everything and must post nothing. Deferring here would push level-wide work a tick out for
        // no reason, and worse, into a region tick that has not started.
        Result<String> sink = new Result<>();
        Result<String> result = onTickThreadHolding(Region.forLevel(DIMENSION), context -> {
            sink.local = ActiveNavigations.route(
                    List.of("anything"), Arrays.asList(far), context, item -> true, sink::post);
            return sink;
        });

        assertThat(result.local).containsExactly("anything");
        assertThat(result.posted).isEmpty();
    }

    @Test
    void doesNotSpendAMessageOnWorkTheOwnerWouldReject() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        Region near = regionizer.adopt(0, 0, "test");
        Region far = regionizer.adopt(200, 200, "test");

        // The measured reason this filter exists: a run posted 1 023 655 recomputes of which zero
        // would have done anything on arrival. That is structural, not bad luck — a path recompute
        // only reaches about as far as the path has nodes left, and two distinct regions are always
        // at least 128 blocks apart. The sender reads the foreign mob's position either way, so
        // filtering here costs nothing that has not already been accepted and saves the message.
        Result<String> sink = new Result<>();
        Result<String> result = onTickThreadHolding(near, context -> {
            sink.local = ActiveNavigations.route(
                    List.of("worth-it", "pointless"),
                    Arrays.asList(far, far),
                    context,
                    item -> item.equals("worth-it"),
                    sink::post);
            return sink;
        });

        assertThat(result.local).isEmpty();
        assertThat(result.posted.get(far))
                .as("only the item the owner would act on may cost a message")
                .containsExactly("worth-it");
    }

    @Test
    void postsNothingAtAllWhenTheFilterRejectsEverything() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        Region near = regionizer.adopt(0, 0, "test");
        Region far = regionizer.adopt(200, 200, "test");

        // The common case by a wide margin, and it must cost zero messages — not an empty one.
        Result<String> sink = new Result<>();
        Result<String> result = onTickThreadHolding(near, context -> {
            sink.local = ActiveNavigations.route(
                    List.of("a", "b"), Arrays.asList(far, far), context, item -> false, sink::post);
            return sink;
        });

        assertThat(result.local).isEmpty();
        assertThat(result.posted).isEmpty();
    }

    @Test
    void theFilterNeverAppliesToLocalWork() {
        ThreadedRegionizer regionizer = twoDistantRegions();
        Region near = regionizer.adopt(0, 0, "test");

        // Locally owned navigations go back to vanilla's loop unfiltered, because that loop applies
        // shouldRecomputePath itself and its body has to stay verbatim. Filtering them here would
        // change vanilla behaviour on the path that is supposed to be untouched.
        Result<String> sink = new Result<>();
        Result<String> result = onTickThreadHolding(near, context -> {
            sink.local = ActiveNavigations.route(
                    List.of("a", "b"), Arrays.asList(near, near), context, item -> false, sink::post);
            return sink;
        });

        assertThat(result.local).containsExactly("a", "b");
        assertThat(result.posted).isEmpty();
    }

    // --- fixtures ------------------------------------------------------------------------------

    /** Captures what the routing decided, so the assertions read as local-versus-posted. */
    private static final class Result<T> {
        List<T> local = new ArrayList<>();
        final Map<Region, List<T>> posted = new HashMap<>();

        void post(Region region, List<T> items) {
            this.posted.computeIfAbsent(region, key -> new ArrayList<>()).addAll(items);
        }
    }

    /**
     * Runs {@code body} on a real {@link TickThread} holding {@code region}. The claim is carried by
     * the thread's type, so a test cannot fake holding one any more than a mod can.
     */
    private static <T> Result<T> onTickThreadHolding(
            Region region,
            java.util.function.Function<net.neoforged.neoforge.tessera.thread.RegionContext, Result<T>> body) {
        AtomicReference<Result<T>> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread thread = new TickThread(() -> {
            TickThread.enterRegion(region);
            try {
                result.set(body.apply(TickThread.currentContext()));
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                TickThread.exitRegion();
            }
        }, "active-navigation-routing-test");

        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }

        if (failure.get() != null) {
            throw new AssertionError("routing failed on the tick thread", failure.get());
        }
        return result.get();
    }
}
