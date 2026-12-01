/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Exercises the partition directly rather than through a running server.
 * <p>
 * Merge and split are pure logic over coordinates, and a server boot is a poor instrument for
 * them: it takes minutes, and it only reaches the cases its chunk-loading order happens to produce.
 * A live run of this code went a full session without a single merge — not because merging was
 * broken, but because forceloading a rectangle never bridges two separate regions. The cases that
 * matter have to be constructed deliberately.
 */
public class ThreadedRegionizerTest {
    private static ThreadedRegionizer newRegionizer() {
        return new ThreadedRegionizer(Level.OVERWORLD);
    }

    private static long section(int x, int z) {
        return RegionSections.asLong(x, z);
    }

    private static void assertSound(ThreadedRegionizer regionizer) {
        assertThat(regionizer.verifyInvariants())
                .as("partition invariants")
                .isZero();
    }

    @Test
    void distantSectionsStayInSeparateRegions() {
        ThreadedRegionizer regionizer = newRegionizer();
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(10, 0));

        assertThat(regionizer.regionCount()).isEqualTo(2);
        assertThat(regionizer.regionAt(section(0, 0))).isNotSameAs(regionizer.regionAt(section(10, 0)));
        assertSound(regionizer);
    }

    @Test
    void neighbouringSectionsShareARegion() {
        ThreadedRegionizer regionizer = newRegionizer();
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(1, 0));
        regionizer.addSection(section(1, 1));

        assertThat(regionizer.regionCount()).isEqualTo(1);
        assertThat(regionizer.regionAt(section(0, 0))).isSameAs(regionizer.regionAt(section(1, 1)));
        assertSound(regionizer);
    }

    /**
     * The case a rectangular forceload never produces: a section arriving between two established
     * regions has to fuse them, not pick one.
     */
    @Test
    void bridgingSectionMergesTwoRegions() {
        ThreadedRegionizer regionizer = newRegionizer();
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(4, 0));
        regionizer.addSection(section(1, 0));
        regionizer.addSection(section(3, 0));
        assertThat(regionizer.regionCount()).as("still a gap at x=2").isEqualTo(2);

        regionizer.addSection(section(2, 0));

        assertThat(regionizer.regionCount()).as("the gap is closed").isEqualTo(1);
        assertThat(regionizer.regionAt(section(0, 0))).isSameAs(regionizer.regionAt(section(4, 0)));
        assertThat(regionizer.summary()).contains("1 merge(s)");
        assertSound(regionizer);
    }

    @Test
    void bridgingSectionMergesFourRegionsAtOnce() {
        ThreadedRegionizer regionizer = newRegionizer();
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(2, 0));
        regionizer.addSection(section(0, 2));
        regionizer.addSection(section(2, 2));
        assertThat(regionizer.regionCount()).isEqualTo(4);

        regionizer.addSection(section(1, 1));

        assertThat(regionizer.regionCount()).isEqualTo(1);
        assertThat(regionizer.regionAt(section(0, 0)).sectionCount()).isEqualTo(5);
        assertSound(regionizer);
    }

    @Test
    void removingACutSectionSplitsTheRegion() {
        ThreadedRegionizer regionizer = newRegionizer();
        for (int x = 0; x <= 4; x++) {
            regionizer.addSection(section(x, 0));
        }

        assertThat(regionizer.regionCount()).isEqualTo(1);

        regionizer.removeSection(section(2, 0));

        assertThat(regionizer.regionCount()).as("the line is cut in two").isEqualTo(2);
        assertThat(regionizer.regionAt(section(0, 0))).isNotSameAs(regionizer.regionAt(section(4, 0)));
        assertThat(regionizer.summary()).contains("1 split(s)");
        assertSound(regionizer);
    }

    @Test
    void removingALeafSectionDoesNotSplit() {
        ThreadedRegionizer regionizer = newRegionizer();
        for (int x = 0; x <= 4; x++) {
            regionizer.addSection(section(x, 0));
        }

        regionizer.removeSection(section(4, 0));

        assertThat(regionizer.regionCount()).isEqualTo(1);
        assertThat(regionizer.summary()).contains("0 split(s)");
        assertSound(regionizer);
    }

    @Test
    void emptyingARegionRetiresIt() {
        ThreadedRegionizer regionizer = newRegionizer();
        regionizer.addSection(section(7, 7));
        assertThat(regionizer.regionCount()).isEqualTo(1);

        regionizer.removeSection(section(7, 7));

        assertThat(regionizer.regionCount()).isZero();
        assertThat(regionizer.sectionCount()).isZero();
        assertSound(regionizer);
    }

    /**
     * A section spans many chunks and must outlive all but the last of them.
     */
    @Test
    void sectionSurvivesUntilItsLastChunkUnloads() {
        ThreadedRegionizer regionizer = newRegionizer();
        int chunksPerSide = 1 << RegionSections.SHIFT;

        for (int cx = 0; cx < chunksPerSide; cx++) {
            for (int cz = 0; cz < chunksPerSide; cz++) {
                regionizer.addChunk(cx, cz);
            }
        }

        assertThat(regionizer.sectionCount()).as("all those chunks are one section").isEqualTo(1);

        for (int cx = 0; cx < chunksPerSide; cx++) {
            for (int cz = 0; cz < chunksPerSide; cz++) {
                if (cx == chunksPerSide - 1 && cz == chunksPerSide - 1) {
                    continue;
                }

                regionizer.removeChunk(cx, cz);
            }
        }

        assertThat(regionizer.sectionCount()).as("one chunk still holds it").isEqualTo(1);

        regionizer.removeChunk(chunksPerSide - 1, chunksPerSide - 1);

        assertThat(regionizer.sectionCount()).isZero();
        assertSound(regionizer);
    }

    /**
     * A split cannot decide which half an opaque message belongs to, so it waits.
     */
    @Test
    void splitIsDeferredWhileMailIsPending() {
        ThreadedRegionizer regionizer = newRegionizer();
        for (int x = 0; x <= 4; x++) {
            regionizer.addSection(section(x, 0));
        }

        Region region = regionizer.regionAt(section(2, 0));
        region.inbox().post(() -> {});

        regionizer.removeSection(section(2, 0));

        assertThat(regionizer.regionCount()).as("split held back").isEqualTo(1);
        assertThat(regionizer.summary()).contains("1 split(s) deferred");
    }

    /**
     * The property that matters is not that any particular sequence works, but that no sequence
     * breaks it. Random churn is a far better instrument for that than hand-picked cases.
     */
    @Test
    void invariantsHoldUnderRandomChurn() {
        ThreadedRegionizer regionizer = newRegionizer();
        Random random = new Random(20260727L);

        for (int step = 0; step < 4000; step++) {
            int x = random.nextInt(12) - 6;
            int z = random.nextInt(12) - 6;

            if (random.nextBoolean()) {
                regionizer.addSection(section(x, z));
            } else {
                regionizer.removeSection(section(x, z));
            }

            assertThat(regionizer.verifyInvariants())
                    .as("invariants after step %d (%d, %d)", step, x, z)
                    .isZero();
        }
    }

    /**
     * Every live section resolves to exactly one region, and that region agrees it owns it.
     */
    @Test
    void ownershipLookupAgreesWithRegionMembership() {
        ThreadedRegionizer regionizer = newRegionizer();
        Random random = new Random(99L);
        for (int i = 0; i < 300; i++) {
            regionizer.addSection(section(random.nextInt(20) - 10, random.nextInt(20) - 10));
        }

        for (Region region : regionizer.regions()) {
            region.sections().forEach(s -> assertThat(regionizer.regionAt(s)).isSameAs(region));
            assertThat(region.covers(Level.OVERWORLD, region.sections().iterator().nextLong())).isTrue();
            assertThat(region.covers(Level.NETHER, region.sections().iterator().nextLong())).isFalse();
        }

        assertSound(regionizer);
    }

    // --- the partition has to shrink, not only grow ----------------------------------------------

    @Test
    @DisplayName("ground adopted from a tick leaves the partition again when the world unloads")
    void adoptedGroundIsReleasedAgain() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(
                ResourceKey.create(Registries.DIMENSION, ResourceLocation.fromNamespaceAndPath("tessera", "adopt_release")));

        // One real chunk load, the way ChunkEvent.Load feeds the partition.
        regionizer.addChunk(0, 0);

        // And one adoption, the way a tick feeds it when it meets ground nobody claims. Same
        // section. addChunk has two callers; removeChunk has one, and it is the chunk event.
        regionizer.adopt(5, 5, "test");

        assertThat(regionizer.sectionCount()).as("both are in section (0,0)").isEqualTo(1);
        assertThat(regionizer.sectionsAdded()).isEqualTo(1);

        // The world unloads. Only the chunk that was really loaded gets an unload event — nothing
        // will ever announce (5, 5), because nothing ever loaded it.
        regionizer.removeChunk(0, 0);

        assertThat(regionizer.sectionsRemoved())
                .as("a section whose only real chunk is gone must leave the partition")
                .isEqualTo(1);
        assertThat(regionizer.sectionCount())
                .as("otherwise the partition only ever grows, and no region can ever split")
                .isZero();
    }

    @Test
    @DisplayName("added and removed sections balance over a load and unload cycle")
    void sectionCountersBalance() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(
                ResourceKey.create(Registries.DIMENSION, ResourceLocation.fromNamespaceAndPath("tessera", "balance")));

        for (int cx = 0; cx < 8; cx++) {
            for (int cz = 0; cz < 8; cz++) {
                regionizer.addChunk(cx, cz);
            }
        }
        assertThat(regionizer.sectionCount()).isEqualTo(1);

        for (int cx = 0; cx < 8; cx++) {
            for (int cz = 0; cz < 8; cz++) {
                regionizer.removeChunk(cx, cz);
            }
        }

        assertThat(regionizer.sectionsAdded()).isEqualTo(regionizer.sectionsRemoved());
        assertThat(regionizer.sectionCount()).isZero();
    }
}
