/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.state.RegionizedSubTickCounter;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.junit.jupiter.api.Test;

/**
 * The scheduled-tick tie-breaker, once it is counted per region instead of per level.
 *
 * <h2>What is worth asserting</h2>
 * Not "the numbers are unique" — they deliberately are not, across regions, and paying for that
 * would mean an atomic on the schedule path. What has to hold is the property the counter exists
 * for: within one region the numbers keep climbing, and they keep climbing <i>through</i> the
 * partition changing underneath, so a region never hands out a tie-breaker that sorts ahead of
 * ticks already pending on ground it just took over. That is the part a merge or a fresh region
 * could silently break, and the part a server run would never notice.
 */
public class RegionizedSubTickCounterTest {
    private static long section(int x, int z) {
        return RegionSections.asLong(x, z);
    }

    /**
     * Runs {@code body} while holding {@code region}, on a real {@link TickThread} — the claim is
     * carried by the thread's type, so there is no way to fake holding one.
     */
    private static void inRegion(Region region, Runnable body) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new TickThread(() -> {
            TickThread.enterRegion(region);
            try {
                body.run();
            } catch (Throwable throwable) {
                failure.set(throwable);
            } finally {
                TickThread.exitRegion();
            }
        }, "junit-region");

        thread.start();
        try {
            thread.join(30_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }

        if (failure.get() instanceof RuntimeException runtime) {
            throw runtime;
        } else if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    private static List<Long> drawIn(RegionizedSubTickCounter counter, Region region, int count) {
        List<Long> drawn = new ArrayList<>(count);
        inRegion(region, () -> {
            for (int i = 0; i < count; i++) {
                drawn.add(counter.next());
            }
        });

        return drawn;
    }

    @Test
    void eachRegionCountsUpOnItsOwn() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(8, 0));
        Region left = regionizer.regionAt(section(0, 0));
        Region right = regionizer.regionAt(section(8, 0));
        assertThat(left).isNotSameAs(right);

        RegionizedSubTickCounter counter = new RegionizedSubTickCounter();

        assertThat(drawIn(counter, left, 5)).containsExactly(0L, 1L, 2L, 3L, 4L);
        assertThat(drawIn(counter, left, 3)).as("left continues where it left off").containsExactly(5L, 6L, 7L);
        assertThat(drawIn(counter, right, 3)).as("right is independent, not a continuation").containsExactly(0L, 1L, 2L);
    }

    @Test
    void theLevelWideCounterIsUsedWhenNoRegionIsHeld() {
        RegionizedSubTickCounter counter = new RegionizedSubTickCounter();

        assertThat(counter.next()).isEqualTo(0L);
        assertThat(counter.next()).isEqualTo(1L);
        assertThat(counter.highWaterMark()).isEqualTo(2L);
    }

    /**
     * The case the high-water mark exists for: ground that has been counting for a long time is cut
     * in two, and the half that becomes a new region must not restart below the ticks already
     * pending on it.
     */
    @Test
    void aRegionBornFromASplitStartsAboveWhatItInherited() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        for (int x = 0; x <= 4; x++) {
            regionizer.addSection(section(x, 0));
        }

        assertThat(regionizer.regionCount()).isEqualTo(1);
        Region whole = regionizer.regionAt(section(0, 0));

        RegionizedSubTickCounter counter = new RegionizedSubTickCounter();
        drawIn(counter, whole, 1000);

        regionizer.removeSection(section(2, 0));
        assertThat(regionizer.regionCount()).as("cut in two").isEqualTo(2);

        Region survivor = regionizer.regionAt(section(0, 0));
        Region born = regionizer.regionAt(section(4, 0));
        assertThat(survivor).isNotSameAs(born);

        assertThat(counter.highWaterMark()).as("the mark rose to what the source had reached").isGreaterThanOrEqualTo(1000L);
        assertThat(drawIn(counter, born, 1)).as("the new half does not restart at zero").containsExactly(1000L);
    }

    /**
     * A merge hands the survivor ground whose pending ticks were numbered by the absorbed region.
     * Continuing from the lower of the two counters would put the survivor's next ticks in front of
     * them.
     */
    @Test
    void mergeContinuesFromTheHigherOfTheTwoCounters() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(4, 0));
        Region quiet = regionizer.regionAt(section(0, 0));
        Region busy = regionizer.regionAt(section(4, 0));

        RegionizedSubTickCounter counter = new RegionizedSubTickCounter();
        drawIn(counter, quiet, 10);
        drawIn(counter, busy, 500);

        // Bridge them into one.
        regionizer.addSection(section(1, 0));
        regionizer.addSection(section(3, 0));
        regionizer.addSection(section(2, 0));
        assertThat(regionizer.regionCount()).isEqualTo(1);

        Region merged = regionizer.regionAt(section(0, 0));
        assertThat(drawIn(counter, merged, 1))
                .as("the merged region continues above the busier half, not the quieter one")
                .containsExactly(500L);
    }

    /**
     * The property that has to survive arbitrary churn: whatever the partition does, a region's own
     * sequence never goes backwards and never repeats a number it has already handed out.
     */
    @Test
    void aRegionNeverRepeatsOrRewindsItsOwnSequenceUnderChurn() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        RegionizedSubTickCounter counter = new RegionizedSubTickCounter();
        java.util.Random random = new java.util.Random(14_5L);

        java.util.Map<Region, Long> lastSeen = new java.util.HashMap<>();

        for (int step = 0; step < 800; step++) {
            int x = random.nextInt(6) - 3;
            int z = random.nextInt(6) - 3;

            if (random.nextBoolean()) {
                regionizer.addSection(section(x, z));
            } else {
                regionizer.removeSection(section(x, z));
            }

            assertThat(regionizer.verifyInvariants()).as("partition sound at step %d", step).isZero();

            final int currentStep = step;
            for (Region region : regionizer.regions()) {
                long drawn = drawIn(counter, region, 1).get(0);
                Long previous = lastSeen.put(region, drawn);
                if (previous != null) {
                    assertThat(drawn)
                            .as("step %d: %s handed out %d after %d", currentStep, region.name(), drawn, previous)
                            .isGreaterThan(previous);
                }

                assertThat(drawn).as("step %d: never negative", currentStep).isNotNegative();
            }
        }
    }
}
