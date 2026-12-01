/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import java.util.function.LongFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.RegionizedState;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.jetbrains.annotations.Nullable;

/**
 * The pathfinding cache, one per region rather than one per level.
 *
 * <h2>Why this one is not merely a torn data structure</h2>
 * {@link PathTypeCache} is not a map. It is two parallel arrays of fixed size, addressed by a hash
 * of the position — so concurrent use does not corrupt a structure, it mixes up a pair. One thread
 * writes {@code positions[j]}, another writes {@code pathTypes[j]}, and the slot now claims that
 * some position has another position's path type. Nothing throws. A mob simply walks into lava,
 * once, and nothing in the log connects that to the two threads that pathfound a second earlier.
 * Making the arrays thread-safe would not help: the defect is the pairing, not the access.
 * <p>
 * Partitioning fits this one exactly, which is why it gets the {@link RegionizedState} treatment
 * rather than the concurrent-structure treatment the entity indices needed. The rule that makes it
 * work: <b>whoever reads a position also invalidates it</b>. {@code invalidate} is driven by
 * {@code onBlockStateChange} under the claim covering the block, and pathfinding only asks about
 * ground its own region owns. Reader and invalidator are therefore always the same region, and a
 * per-region cache can never answer for ground it does not control.
 *
 * <h2>Migration is forgetting</h2>
 * All three events throw the cache away. A cache owes exactly one thing — never to answer wrongly —
 * and forgetting satisfies that unconditionally, where reasoning about which entries survived a
 * split does not. On a split it is also genuinely necessary: entries for sections that moved to
 * another region would go stale the moment that region edits them, and would come back to life if
 * the section ever returned. Merge could in principle keep the survivor's half, since it owns a
 * superset and nothing it holds can be stale; discarding it too costs one array of 4096 slots at
 * merge frequency and removes the need to have been right about that.
 */
public final class RegionizedPathTypeCache extends PathTypeCache {
    /**
     * A cache that can be replaced wholesale. Migration swaps the instance rather than clearing the
     * arrays, which keeps the discard out of {@code PathTypeCache} — a patched Minecraft class,
     * where every added line is rebase cost — and makes "was it discarded" observable by identity
     * in a test instead of only by behaviour.
     */
    private static final class Holder {
        private PathTypeCache cache = new PathTypeCache();
    }

    private final ResourceKey<Level> dimension;

    private final RegionizedState<Holder> state;

    /**
     * For ground no region claims: the client, and server work that runs before the partition knows
     * about an area. Inventing ownership for code that legitimately has none is what the fallback
     * in the entity section index exists to avoid, and the same applies here.
     */
    private final PathTypeCache unpartitioned = new PathTypeCache();

    @Nullable
    private ThreadedRegionizer regionizer;

    public RegionizedPathTypeCache(ResourceKey<Level> dimension) {
        this.dimension = dimension;
        this.state = new RegionizedState<>() {
            @Override
            protected Holder create(Region region) {
                return new Holder();
            }

            @Override
            protected void mergeInto(Holder from, Holder into) {
                from.cache = new PathTypeCache();
                into.cache = new PathTypeCache();
            }

            @Override
            protected void split(Holder source, Region sourceRegion, LongFunction<Region> ownerOf) {
                source.cache = new PathTypeCache();
            }

            @Override
            protected void sectionRetired(Holder value, long section) {
                value.cache = new PathTypeCache();
            }
        };
    }

    @Override
    public PathType getOrCompute(BlockGetter level, BlockPos pos) {
        return this.cacheFor(pos).getOrCompute(level, pos);
    }

    @Override
    public void invalidate(BlockPos pos) {
        this.cacheFor(pos).invalidate(pos);
        // Also the unpartitioned one: a position can have been cached there before any region
        // claimed its ground, and that entry would outlive the region and answer stale afterwards.
        this.unpartitioned.invalidate(pos);
    }

    /**
     * {@return the cache belonging to whoever owns {@code pos}}
     * <p>
     * The fast path is the one that runs millions of times: a region thread asking about ground it
     * owns, answered from the claim it is already holding, without touching the partition at all.
     * Only a level-wide caller — or a query about ground outside the caller's own region, which the
     * ownership checks report separately — pays for the lookup.
     */
    public PathTypeCache cacheFor(BlockPos pos) {
        long section = RegionSections.fromBlock(pos);

        RegionContext context = TickThread.currentContext();
        if (context != null && !context.region().isLevelWide() && context.region().covers(this.dimension, section)) {
            return this.state.get(context.region()).cache;
        }

        Region owner = this.regionizer().regionAt(section);
        return owner == null ? this.unpartitioned : this.state.get(owner).cache;
    }

    private ThreadedRegionizer regionizer() {
        // Resolved once and remembered. The race is benign: two threads may both resolve it, and
        // both get the same instance, because the regionizer for a dimension is created once.
        ThreadedRegionizer resolved = this.regionizer;
        if (resolved == null) {
            resolved = Tessera.regionizerFor(this.dimension);
            this.regionizer = resolved;
        }

        return resolved;
    }
}
