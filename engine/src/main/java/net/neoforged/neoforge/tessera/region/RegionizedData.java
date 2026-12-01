/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.region;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * Storage for engine state that a level keeps in one place but that a regionised tick cannot share.
 *
 * <h2>The third category</h2>
 * Ownership so far has been about world state — blocks, entities, the chunks holding them. Auditing
 * {@code Level} and {@code ServerLevel} turned up a category that is neither: the engine's own
 * bookkeeping. A neighbour-update stack, a block-event set, a pathfinding cache, a sub-tick counter.
 * None of it is world state, none of it is covered by the ownership checks, and all of it is a
 * single mutable object that every region reaches for. The clean-room run failed on exactly one of
 * these — two workers pushing onto one {@code ArrayDeque} inside {@code CollectingNeighborUpdater}.
 *
 * <h2>Two lifetimes, two answers</h2>
 * <b>Tick-local</b> state exists only for the duration of a call and is empty between them. It needs
 * no identity beyond "whoever is running right now", so it is held per thread. Merging and splitting
 * regions cannot disturb what is not there when they happen. The neighbour updater is this kind.
 * <p>
 * <b>Region-lifetime</b> state outlives individual ticks and belongs to a specific area — pending
 * block events, scheduled ticks. That kind has to be keyed by region and migrated when regions merge
 * or split, which is materially harder and is not what this class does. Keeping the distinction
 * explicit is the point: reaching for the harder mechanism when the simpler one suffices adds
 * merge/split correctness burden for nothing.
 *
 * @param <T> the per-thread, per-level value
 */
public final class RegionizedData<T> {
    private final ThreadLocal<Map<ResourceKey<Level>, T>> perThread = ThreadLocal.withInitial(HashMap::new);

    private final Function<Level, T> factory;

    public RegionizedData(Function<Level, T> factory) {
        this.factory = factory;
    }

    /**
     * {@return this thread's instance for {@code level}, creating it on first use}
     * <p>
     * One per level rather than one per thread, because a worker ticks different levels in turn and
     * these objects are usually bound to the level that created them.
     */
    public T get(Level level) {
        return this.perThread.get().computeIfAbsent(level.dimension(), k -> this.factory.apply(level));
    }
}
