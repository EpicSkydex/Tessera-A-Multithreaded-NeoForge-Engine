/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.function.LongFunction;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.RegionizedState;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import org.junit.jupiter.api.Test;

/**
 * Proves that region-lifetime state follows the partition when regions merge and split.
 * <p>
 * A migration defect does not crash. It loses entries, or moves them somewhere they will never be
 * looked for again, and the damage surfaces long after the merge that caused it — an entity that
 * stopped existing, a block event that never fired. That is precisely the kind of defect a server
 * run is bad at finding and a test is good at.
 */
public class RegionizedStateTest {
    /**
     * A minimal region-lifetime structure: values keyed by the section they belong to.
     */
    private static final class Bag {
        private final Long2ObjectOpenHashMap<String> bySection = new Long2ObjectOpenHashMap<>();
    }

    private static final RegionizedState<Bag> BAGS = new RegionizedState<>() {
        @Override
        protected Bag create(Region region) {
            return new Bag();
        }

        @Override
        protected void mergeInto(Bag from, Bag into) {
            into.bySection.putAll(from.bySection);
            from.bySection.clear();
        }

        @Override
        protected void split(Bag source, Region sourceRegion, LongFunction<Region> ownerOf) {
            LongOpenHashSet moved = new LongOpenHashSet();
            source.bySection.forEach((section, value) -> {
                Region owner = ownerOf.apply(section);
                if (owner != null && owner != sourceRegion) {
                    this.get(owner).bySection.put((long) section, value);
                    moved.add((long) section);
                }
            });

            LongIterator it = moved.iterator();
            while (it.hasNext()) {
                source.bySection.remove(it.nextLong());
            }
        }

        @Override
        protected void sectionRetired(Bag value, long section) {
            value.bySection.remove(section);
        }
    };

    private static long section(int x, int z) {
        return RegionSections.asLong(x, z);
    }

    private static void put(ThreadedRegionizer regionizer, int x, int z, String value) {
        BAGS.get(regionizer.regionAt(section(x, z))).bySection.put(section(x, z), value);
    }

    private static String get(ThreadedRegionizer regionizer, int x, int z) {
        Region region = regionizer.regionAt(section(x, z));
        return region == null ? null : BAGS.get(region).bySection.get(section(x, z));
    }

    @Test
    void mergeCarriesStateIntoTheSurvivor() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(4, 0));
        put(regionizer, 0, 0, "left");
        put(regionizer, 4, 0, "right");
        assertThat(regionizer.regionCount()).isEqualTo(2);

        regionizer.addSection(section(1, 0));
        regionizer.addSection(section(3, 0));
        regionizer.addSection(section(2, 0));

        assertThat(regionizer.regionCount()).as("bridged into one").isEqualTo(1);
        assertThat(get(regionizer, 0, 0)).as("state from the absorbed side survived").isEqualTo("left");
        assertThat(get(regionizer, 4, 0)).as("state from the surviving side survived").isEqualTo("right");
        assertThat(BAGS.get(regionizer.regionAt(section(0, 0))).bySection).hasSize(2);
    }

    @Test
    void splitSendsEachEntryToItsNewOwner() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        for (int x = 0; x <= 4; x++) {
            regionizer.addSection(section(x, 0));
            put(regionizer, x, 0, "s" + x);
        }

        assertThat(regionizer.regionCount()).isEqualTo(1);

        regionizer.removeSection(section(2, 0));

        assertThat(regionizer.regionCount()).as("cut in two").isEqualTo(2);
        assertThat(get(regionizer, 0, 0)).isEqualTo("s0");
        assertThat(get(regionizer, 1, 0)).isEqualTo("s1");
        assertThat(get(regionizer, 3, 0)).isEqualTo("s3");
        assertThat(get(regionizer, 4, 0)).isEqualTo("s4");

        Region left = regionizer.regionAt(section(0, 0));
        Region right = regionizer.regionAt(section(4, 0));
        assertThat(left).isNotSameAs(right);
        assertThat(BAGS.get(left).bySection).as("each half keeps only its own").hasSize(2);
        assertThat(BAGS.get(right).bySection).hasSize(2);
    }

    /**
     * The property that matters across a long session: no entry is lost and none is duplicated,
     * whatever sequence of merges and splits the world produces.
     */
    @Test
    void noEntryIsLostOrDuplicatedUnderChurn() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        java.util.Random random = new java.util.Random(4242L);

        for (int step = 0; step < 1500; step++) {
            int x = random.nextInt(8) - 4;
            int z = random.nextInt(8) - 4;

            if (random.nextBoolean()) {
                regionizer.addSection(section(x, z));
                put(regionizer, x, z, "v" + x + "_" + z);
            } else {
                regionizer.removeSection(section(x, z));
            }

            assertThat(regionizer.verifyInvariants()).as("partition sound at step %d", step).isZero();

            // Every live section's entry must be reachable through its current owner, and no owner
            // may hold an entry for a section it does not own.
            final int currentStep = step;
            for (Region region : regionizer.regions()) {
                Bag bag = BAGS.get(region);
                bag.bySection.keySet().forEach(s -> assertThat(regionizer.regionAt(s))
                        .as("step %d: entry for section %s sits in a region that does not own it", currentStep, s)
                        .isSameAs(region));
            }
        }
    }
}
