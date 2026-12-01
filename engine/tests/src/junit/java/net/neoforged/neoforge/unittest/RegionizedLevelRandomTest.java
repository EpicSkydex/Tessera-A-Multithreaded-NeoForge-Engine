/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.state.RegionizedLevelRandom;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.junit.jupiter.api.Test;

/**
 * The level's randomness, once each region owns its own stream.
 *
 * <h2>The property that matters</h2>
 * Not that the numbers are random — they come from vanilla's own generator either way. What the
 * partitioning has to buy is <b>isolation</b>: a region's sequence must be a function of that
 * region's own draws and nothing else. A per-thread stream would pass every naive test and fail
 * this one, because a worker ticks several regions in turn and its single stream would be consumed
 * by whichever regions happened to land on it, in whatever order the scheduler chose.
 * <p>
 * Isolation is only observable if the seeds are the same in both halves of the comparison, which is
 * why the class takes a seed supplier. With unpredictable seeds there is nothing to compare.
 */
public class RegionizedLevelRandomTest {
    private static long section(int x, int z) {
        return RegionSections.asLong(x, z);
    }

    /** Deterministic, so two identically built partitions hand out identical region seeds. */
    private static LongSupplier countingSeeds() {
        AtomicLong next = new AtomicLong(0x9E3779B97F4A7C15L);
        return () -> next.getAndAdd(0x9E3779B97F4A7C15L);
    }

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
        }, "junit-region-random");

        thread.start();
        try {
            thread.join(30_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }

        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    private static List<Integer> drawIn(RegionizedLevelRandom random, Region region, int count) {
        List<Integer> drawn = new ArrayList<>(count);
        inRegion(region, () -> {
            for (int i = 0; i < count; i++) {
                drawn.add(random.nextInt());
            }
        });

        return drawn;
    }

    private static RandomSource sourceIn(RegionizedLevelRandom random, Region region) {
        AtomicReference<RandomSource> seen = new AtomicReference<>();
        inRegion(region, () -> seen.set(random.currentSource()));
        return seen.get();
    }

    private static ThreadedRegionizer twoRegions() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(8, 0));
        return regionizer;
    }

    /**
     * The whole point, stated as an experiment: one region draws ten numbers; in a second, identical
     * world, the same region draws five, another region draws a hundred, and then the first draws
     * five more. The two sequences must be the same. A shared stream fails this, and so does a
     * per-thread one as soon as both regions land on the same worker.
     */
    @Test
    void oneRegionsSequenceIsUnaffectedByWhatOtherRegionsDraw() {
        ThreadedRegionizer undisturbed = twoRegions();
        RegionizedLevelRandom first = new RegionizedLevelRandom(countingSeeds());
        List<Integer> alone = drawIn(first, undisturbed.regionAt(section(0, 0)), 10);

        ThreadedRegionizer interleaved = twoRegions();
        RegionizedLevelRandom second = new RegionizedLevelRandom(countingSeeds());
        Region left = interleaved.regionAt(section(0, 0));
        Region right = interleaved.regionAt(section(8, 0));

        List<Integer> withNoise = new ArrayList<>(drawIn(second, left, 5));
        drawIn(second, right, 100);
        withNoise.addAll(drawIn(second, left, 5));

        assertThat(withNoise).as("a region's stream is its own, whatever the neighbours do").isEqualTo(alone);
    }

    @Test
    void regionsDoNotShareAStream() {
        ThreadedRegionizer regionizer = twoRegions();
        RegionizedLevelRandom random = new RegionizedLevelRandom(countingSeeds());

        Region left = regionizer.regionAt(section(0, 0));
        Region right = regionizer.regionAt(section(8, 0));

        assertThat(sourceIn(random, left)).isNotSameAs(sourceIn(random, right));
        assertThat(sourceIn(random, left)).as("and a region keeps the one it has").isSameAs(sourceIn(random, left));
    }

    @Test
    void aCallerHoldingNoRegionGetsTheLevelWideStream() {
        ThreadedRegionizer regionizer = twoRegions();
        RegionizedLevelRandom random = new RegionizedLevelRandom(countingSeeds());

        RandomSource fallback = random.currentSource();
        assertThat(fallback).isNotNull();
        assertThat(random.currentSource()).as("stable").isSameAs(fallback);
        assertThat(sourceIn(random, regionizer.regionAt(section(0, 0))))
                .as("and it is not any region's stream")
                .isNotSameAs(fallback);
    }

    // -- migration ------------------------------------------------------------------------------

    @Test
    void mergeLeavesTheSurvivorsStreamRunning() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(4, 0));

        RegionizedLevelRandom random = new RegionizedLevelRandom(countingSeeds());
        Region big = regionizer.regionAt(section(0, 0));
        Region small = regionizer.regionAt(section(4, 0));
        RandomSource bigBefore = sourceIn(random, big);
        RandomSource smallBefore = sourceIn(random, small);
        assertThat(bigBefore).isNotSameAs(smallBefore);

        // Bridge them: the largest neighbour survives and absorbs the other.
        regionizer.addSection(section(1, 0));
        regionizer.addSection(section(3, 0));
        regionizer.addSection(section(2, 0));
        assertThat(regionizer.regionCount()).isEqualTo(1);

        Region merged = regionizer.regionAt(section(0, 0));
        RandomSource after = sourceIn(random, merged);

        assertThat(after).as("the survivor kept its stream rather than starting over").isSameAs(bigBefore);
        assertThat(after).as("and did not adopt the absorbed region's").isNotSameAs(smallBefore);
    }

    @Test
    void splitLeavesTheSourceAloneAndGivesTheNewRegionAFreshStream() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        for (int x = 0; x <= 4; x++) {
            regionizer.addSection(section(x, 0));
        }

        assertThat(regionizer.regionCount()).isEqualTo(1);

        RegionizedLevelRandom random = new RegionizedLevelRandom(countingSeeds());
        Region whole = regionizer.regionAt(section(0, 0));
        RandomSource before = sourceIn(random, whole);
        List<Integer> drawnBefore = drawIn(random, whole, 5);

        regionizer.removeSection(section(2, 0));
        assertThat(regionizer.regionCount()).as("cut in two").isEqualTo(2);

        Region survivor = regionizer.regionAt(section(0, 0));
        Region born = regionizer.regionAt(section(4, 0));

        assertThat(sourceIn(random, survivor)).as("the surviving half carries on").isSameAs(before);
        assertThat(sourceIn(random, born)).as("the new half starts fresh").isNotSameAs(before);
        assertThat(drawnBefore).as("sanity: the source really had been drawing").hasSize(5);
    }

    @Test
    void retiringASectionDoesNotDisturbTheStream() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addSection(section(0, 0));
        regionizer.addSection(section(1, 0));

        RegionizedLevelRandom random = new RegionizedLevelRandom(countingSeeds());
        Region region = regionizer.regionAt(section(0, 0));
        RandomSource before = sourceIn(random, region);

        regionizer.removeSection(section(1, 0));

        assertThat(sourceIn(random, regionizer.regionAt(section(0, 0))))
                .as("a stream has no place, so losing ground cannot invalidate it")
                .isSameAs(before);
    }

    // -- the block-position counter --------------------------------------------------------------

    /**
     * {@code getBlockRandomPos} scatters random ticks through a chunk by walking a small linear
     * congruential counter. One shared {@code int} means every region reads and writes the same one:
     * not a crash, but the scattering collapses, which is the whole reason the counter exists.
     */
    @Test
    void theBlockPositionCounterIsAlsoPerRegion() {
        ThreadedRegionizer undisturbed = twoRegions();
        RegionizedLevelRandom first = new RegionizedLevelRandom(countingSeeds());
        Region soloRegion = undisturbed.regionAt(section(0, 0));

        List<Integer> alone = new ArrayList<>();
        inRegion(soloRegion, () -> {
            for (int i = 0; i < 8; i++) {
                alone.add(first.nextBlockRandomPosValue());
            }
        });

        ThreadedRegionizer interleaved = twoRegions();
        RegionizedLevelRandom second = new RegionizedLevelRandom(countingSeeds());
        Region left = interleaved.regionAt(section(0, 0));
        Region right = interleaved.regionAt(section(8, 0));

        List<Integer> withNoise = new ArrayList<>();
        inRegion(left, () -> {
            for (int i = 0; i < 4; i++) {
                withNoise.add(second.nextBlockRandomPosValue());
            }
        });
        inRegion(right, () -> {
            for (int i = 0; i < 50; i++) {
                second.nextBlockRandomPosValue();
            }
        });
        inRegion(left, () -> {
            for (int i = 0; i < 4; i++) {
                withNoise.add(second.nextBlockRandomPosValue());
            }
        });

        assertThat(withNoise).as("the counter walks per region, not per level").isEqualTo(alone);
    }

    /**
     * Vanilla's step, reproduced exactly. If this drifts, random ticks land somewhere else than they
     * always have, for no reason anyone asked for.
     */
    @Test
    void theCounterWalksVanillasArithmetic() {
        ThreadedRegionizer regionizer = twoRegions();
        RegionizedLevelRandom random = new RegionizedLevelRandom(countingSeeds());
        Region region = regionizer.regionAt(section(0, 0));

        List<Integer> drawn = new ArrayList<>();
        inRegion(region, () -> {
            for (int i = 0; i < 5; i++) {
                drawn.add(random.nextBlockRandomPosValue());
            }
        });

        for (int i = 1; i < drawn.size(); i++) {
            assertThat(drawn.get(i)).isEqualTo(drawn.get(i - 1) * 3 + 1013904223);
        }
    }

    // -- compatibility ---------------------------------------------------------------------------

    /**
     * Both fields are read and written by mods. A field's type is part of its descriptor, so a
     * change here is a {@code NoSuchFieldError} at runtime rather than a compile error, and only in
     * somebody else's modpack.
     */
    @Test
    void theTwoRandomFieldsKeepTheirShape() throws NoSuchFieldException {
        Field random = Level.class.getDeclaredField("random");
        assertThat(Modifier.isPublic(random.getModifiers())).as("random is public").isTrue();
        assertThat(Modifier.isFinal(random.getModifiers())).as("random is final").isTrue();
        assertThat(random.getType()).as("random is a RandomSource").isEqualTo(RandomSource.class);

        Field randValue = Level.class.getDeclaredField("randValue");
        assertThat(Modifier.isProtected(randValue.getModifiers())).as("randValue is protected").isTrue();
        assertThat(randValue.getType()).as("randValue is an int").isEqualTo(int.class);
    }
}
