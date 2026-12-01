/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.state.RegionizedPathTypeCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The pathfinding cache, once each region keeps its own.
 *
 * <h2>What is checked, and why by identity</h2>
 * The failure this replaces is silent: two threads writing the two parallel arrays leave a slot
 * claiming one position's path type for another's, and the only symptom is a mob walking somewhere
 * it should not. There is no exception to assert on, and computing a path type needs a real level,
 * so behaviour is the wrong thing to test here.
 * <p>
 * What can be checked exactly is the routing and the discarding — that a position is answered from
 * the cache of the region that owns it, and that every migration event really does throw the cache
 * away rather than carry entries into a region that may no longer control the ground they describe.
 * Both are visible as object identity, which is why migration replaces the instance instead of
 * clearing it in place.
 */
public class RegionizedPathTypeCacheTest {
    /** A dimension of its own, so this test cannot disturb the partition another one is using. */
    private static final net.minecraft.resources.ResourceKey<Level> DIMENSION = Level.END;

    private final List<Long> addedSections = new ArrayList<>();

    private ThreadedRegionizer regionizer() {
        return Tessera.regionizerFor(DIMENSION);
    }

    private void addSection(int sx, int sz) {
        long key = RegionSections.asLong(sx, sz);
        this.regionizer().addSection(key);
        this.addedSections.add(key);
    }

    /** A block position inside the given region section. */
    private static BlockPos inSection(int sx, int sz) {
        return new BlockPos(sx * 128 + 8, 64, sz * 128 + 8);
    }

    @AfterEach
    void clearPartition() {
        for (Long key : this.addedSections) {
            this.regionizer().removeSection(key);
        }

        this.addedSections.clear();
    }

    @Test
    void eachRegionAnswersFromItsOwnCache() {
        this.addSection(0, 0);
        this.addSection(1, 0); // adjacent and live, so the merge radius puts it in the same region
        this.addSection(8, 0);

        RegionizedPathTypeCache cache = new RegionizedPathTypeCache(DIMENSION);

        PathTypeCache left = cache.cacheFor(inSection(0, 0));
        PathTypeCache right = cache.cacheFor(inSection(8, 0));

        assertThat(left).as("two regions never share a cache").isNotSameAs(right);
        assertThat(cache.cacheFor(inSection(0, 0))).as("the same region keeps its cache").isSameAs(left);

        // A second position in the same section, and a live neighbouring section that the merge
        // radius guarantees belongs to the same region: both must land in the same cache. A section
        // that is not live at all is a different matter - it has no owner, so it resolves to the
        // fallback rather than being adopted, which is what keeps this from inventing ownership.
        assertThat(cache.cacheFor(new BlockPos(100, 64, 100))).isSameAs(left);
        assertThat(cache.cacheFor(inSection(1, 0))).as("live neighbouring sections share a region").isSameAs(left);
        assertThat(cache.cacheFor(inSection(40, 40))).as("ground nobody claims is not adopted").isNotSameAs(left);
    }

    @Test
    void groundNoRegionClaimsFallsBackRatherThanInventingAnOwner() {
        RegionizedPathTypeCache cache = new RegionizedPathTypeCache(DIMENSION);

        PathTypeCache first = cache.cacheFor(inSection(40, 40));
        assertThat(first).isNotNull();
        assertThat(cache.cacheFor(inSection(41, 41))).as("all unclaimed ground shares the fallback").isSameAs(first);
    }

    @Test
    void mergeThrowsBothCachesAway() {
        this.addSection(0, 0);
        this.addSection(4, 0);

        RegionizedPathTypeCache cache = new RegionizedPathTypeCache(DIMENSION);
        PathTypeCache before = cache.cacheFor(inSection(0, 0));
        PathTypeCache otherBefore = cache.cacheFor(inSection(4, 0));
        assertThat(before).isNotSameAs(otherBefore);

        // Bridge the two into one region.
        this.addSection(1, 0);
        this.addSection(3, 0);
        this.addSection(2, 0);
        assertThat(this.regionizer().regionCount()).isEqualTo(1);

        PathTypeCache after = cache.cacheFor(inSection(0, 0));
        assertThat(after).as("the survivor's cache was discarded, not carried over").isNotSameAs(before);
        assertThat(after).as("nor was the absorbed one adopted").isNotSameAs(otherBefore);
        assertThat(cache.cacheFor(inSection(4, 0))).as("one region, one cache").isSameAs(after);
    }

    /**
     * The event that makes discarding necessary rather than merely tidy: entries for sections that
     * left would go stale the moment their new owner edits them, and would come back to life if the
     * section ever returned.
     */
    @Test
    void splitThrowsTheSourceCacheAway() {
        for (int x = 0; x <= 4; x++) {
            this.addSection(x, 0);
        }

        assertThat(this.regionizer().regionCount()).isEqualTo(1);

        RegionizedPathTypeCache cache = new RegionizedPathTypeCache(DIMENSION);
        PathTypeCache before = cache.cacheFor(inSection(0, 0));

        this.regionizer().removeSection(RegionSections.asLong(2, 0));
        this.addedSections.remove(Long.valueOf(RegionSections.asLong(2, 0)));
        assertThat(this.regionizer().regionCount()).as("cut in two").isEqualTo(2);

        assertThat(cache.cacheFor(inSection(0, 0))).as("the surviving half starts fresh").isNotSameAs(before);
        assertThat(cache.cacheFor(inSection(4, 0))).as("so does the half that became its own region").isNotSameAs(before);
        assertThat(cache.cacheFor(inSection(0, 0)))
                .as("and the two halves do not share")
                .isNotSameAs(cache.cacheFor(inSection(4, 0)));
    }

    @Test
    void retiringASectionThrowsTheOwningCacheAway() {
        this.addSection(0, 0);
        this.addSection(1, 0);

        RegionizedPathTypeCache cache = new RegionizedPathTypeCache(DIMENSION);
        PathTypeCache before = cache.cacheFor(inSection(0, 0));

        this.regionizer().removeSection(RegionSections.asLong(1, 0));
        this.addedSections.remove(Long.valueOf(RegionSections.asLong(1, 0)));

        assertThat(cache.cacheFor(inSection(0, 0)))
                .as("a section leaving the partition invalidates what the region remembered")
                .isNotSameAs(before);
    }

    /**
     * A cache is allowed to forget anything at any time; it is never allowed to answer for ground
     * somebody else controls. Under churn, the invariant is that the cache handed out for a
     * position always belongs to the region that currently owns that position.
     */
    @Test
    void theCacheHandedOutAlwaysBelongsToTheCurrentOwner() {
        RegionizedPathTypeCache cache = new RegionizedPathTypeCache(DIMENSION);
        java.util.Random random = new java.util.Random(1409L);

        for (int step = 0; step < 600; step++) {
            int x = random.nextInt(6) - 3;
            int z = random.nextInt(6) - 3;

            if (random.nextBoolean()) {
                this.addSection(x, z);
            } else {
                long key = RegionSections.asLong(x, z);
                this.regionizer().removeSection(key);
                this.addedSections.remove(Long.valueOf(key));
            }

            assertThat(this.regionizer().verifyInvariants()).as("partition sound at step %d", step).isZero();

            // Every live section must resolve to a cache, and two sections owned by different
            // regions must never resolve to the same one.
            java.util.Map<PathTypeCache, net.neoforged.neoforge.tessera.region.Region> seen = new java.util.HashMap<>();
            for (int sx = -3; sx <= 3; sx++) {
                for (int sz = -3; sz <= 3; sz++) {
                    net.neoforged.neoforge.tessera.region.Region owner = this.regionizer().regionAt(RegionSections.asLong(sx, sz));
                    if (owner == null) {
                        continue;
                    }

                    PathTypeCache resolved = cache.cacheFor(inSection(sx, sz));
                    net.neoforged.neoforge.tessera.region.Region previous = seen.put(resolved, owner);
                    assertThat(previous == null || previous == owner)
                            .as("step %d: one cache served two different regions", step)
                            .isTrue();
                }
            }
        }
    }
}
