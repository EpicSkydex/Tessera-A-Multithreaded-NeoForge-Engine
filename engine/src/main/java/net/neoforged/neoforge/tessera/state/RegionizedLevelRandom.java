/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionizedState;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;

/**
 * The level's randomness, one stream per region.
 *
 * <h2>Why per region and not per thread</h2>
 * A per-thread stream would be trivially safe and quietly wrong. A worker ticks several regions in
 * turn, so its single stream would be consumed by whichever regions happened to land on it, in
 * whatever order the scheduler chose — and that order varies from run to run. Every region's
 * randomness would then depend on which unrelated regions shared its worker. Per-region storage is
 * what makes a region's stream a function of that region's own history and nothing else.
 * <p>
 * What that does and does not buy is worth stating exactly. It removes the cross-region
 * interleaving, so a region's draws no longer depend on other regions or on the scheduler. It does
 * <i>not</i> make a server run reproducible across restarts: region seeds are drawn as regions come
 * into existence, and which ground becomes a region when depends on chunk loading. The determinism
 * gained is isolation, not replay.
 *
 * <h2>Migration: all three events do nothing, on purpose</h2>
 * Unlike the pathfinding cache, whose entries describe specific ground and go stale when that ground
 * changes owner, a random stream describes nothing. It has no place, so there is no place for it to
 * be wrong about.
 * <ul>
 * <li><b>Merge</b> — the survivor keeps its stream; the absorbed one is dropped with its region.
 * Neither is stale, and continuing the survivor's sequence is the least surprising outcome.
 * <li><b>Split</b> — the region that survives keeps its stream and the ones that come into being get
 * fresh ones, which is what happens by construction, because a new region has no stream until it
 * first asks for one.
 * <li><b>Retire</b> — nothing to discard. A section leaving the partition removes ground, and the
 * stream was never about ground.
 * </ul>
 * Recording that as three deliberate no-ops rather than as an absent implementation is the point:
 * the obligation was considered and is genuinely empty here.
 *
 * <h2>The two public fields do not move</h2>
 * {@code Level.random} stays {@code public final RandomSource} and {@code Level.randValue} stays
 * {@code protected int}. A field's type is part of its descriptor, so widening or removing either
 * would be a {@code NoSuchFieldError} in every mod that touches them. Only the instance behind
 * {@code random} changes, to this one.
 * <p>
 * Accepted consequences, both narrow: {@code level.random.setSeed(..)} reseeds the calling region's
 * stream rather than the level's, and a subclass writing {@code randValue} directly no longer steers
 * {@link #nextBlockRandomPosValue()}, which reads the region's counter instead. Both are the price
 * of the field staying where mods expect it.
 */
public final class RegionizedLevelRandom implements RandomSource {
    /**
     * One region's randomness: the general-purpose stream, and the small counter that
     * {@code getBlockRandomPos} walks to pick random-tick positions.
     */
    private static final class Streams {
        private final RandomSource source;

        private int blockRandomPos;

        Streams(RandomSource source) {
            this.source = source;
            // Seeded from the stream itself, so the counter is a function of the region's seed and
            // needs no second source of randomness. Vanilla seeds randValue the same way, from a
            // throwaway RandomSource.
            this.blockRandomPos = source.nextInt();
        }
    }

    private final LongSupplier seeds;

    private final RegionizedState<Streams> state;

    /**
     * For callers holding no region: the client, and server work outside a region tick.
     * <p>
     * Thread-safe rather than plain, unlike the per-region streams. Those are reached by exactly one
     * thread at a time by construction; this one is not, and vanilla's single shared
     * {@code LegacyRandomSource} was already reachable from more than one thread here. Making the
     * fallback atomic costs an uncontended compare-and-set on a path that is not the tick path, and
     * closes a hazard that predates the engine.
     */
    private final Streams unpartitioned;

    public RegionizedLevelRandom() {
        this(RandomSupport::generateUniqueSeed);
    }

    /**
     * Draws region seeds from {@code seeds} instead of the global unique-seed source.
     * <p>
     * Exists so a test can give two identical partitions identical seeds and then check the property
     * that actually matters — that a region's sequence is unchanged by what other regions draw in
     * between. With unpredictable seeds that property is unobservable.
     */
    public RegionizedLevelRandom(LongSupplier seeds) {
        this.seeds = seeds;
        this.unpartitioned = new Streams(RandomSource.createThreadSafe());
        this.state = new RegionizedState<>() {
            @Override
            protected Streams create(Region region) {
                return new Streams(RandomSource.create(RegionizedLevelRandom.this.seeds.getAsLong()));
            }

            @Override
            protected void mergeInto(Streams from, Streams into) {
                // The survivor keeps its stream. Nothing to fold in: a stream is not about ground,
                // so the absorbed region's has nothing the survivor needs.
            }

            @Override
            protected void split(Streams source, Region sourceRegion, LongFunction<Region> ownerOf) {
                // The source keeps its stream; the regions being created get fresh ones the first
                // time they ask, which is the whole of "a new region starts fresh".
            }

            @Override
            protected void sectionRetired(Streams value, long section) {
                // A stream has no place, so a place going away cannot invalidate it.
            }
        };
    }

    private Streams current() {
        RegionContext context = TickThread.currentContext();
        if (context == null || context.region().isLevelWide()) {
            return this.unpartitioned;
        }

        return this.state.get(context.region());
    }

    /**
     * {@return the stream the calling claim draws from} For tests and diagnostics: the identity of
     * this object is what makes "kept its stream" and "started a fresh one" checkable.
     */
    public RandomSource currentSource() {
        return this.current().source;
    }

    /**
     * {@return the next value of this region's block-position counter}
     * <p>
     * Vanilla's {@code randValue} is a three-multiply linear congruential step, walked by
     * {@code getBlockRandomPos} to scatter random ticks through a chunk. The arithmetic is
     * reproduced exactly; only the {@code int} it advances is the region's rather than the level's.
     */
    public int nextBlockRandomPosValue() {
        Streams streams = this.current();
        streams.blockRandomPos = streams.blockRandomPos * 3 + 1013904223;
        return streams.blockRandomPos;
    }

    // -- RandomSource, dispatched to the calling region's stream --------------------------------

    @Override
    public RandomSource fork() {
        return this.current().source.fork();
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        return this.current().source.forkPositional();
    }

    @Override
    public void setSeed(long seed) {
        this.current().source.setSeed(seed);
    }

    @Override
    public int nextInt() {
        return this.current().source.nextInt();
    }

    @Override
    public int nextInt(int bound) {
        return this.current().source.nextInt(bound);
    }

    @Override
    public long nextLong() {
        return this.current().source.nextLong();
    }

    @Override
    public boolean nextBoolean() {
        return this.current().source.nextBoolean();
    }

    @Override
    public float nextFloat() {
        return this.current().source.nextFloat();
    }

    @Override
    public double nextDouble() {
        return this.current().source.nextDouble();
    }

    @Override
    public double nextGaussian() {
        return this.current().source.nextGaussian();
    }
}
