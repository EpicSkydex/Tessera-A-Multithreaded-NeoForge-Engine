/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.region;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;

/**
 * State that belongs to a region and outlives individual ticks.
 *
 * <h2>Why this is separate from {@link RegionizedData}</h2>
 * Tick-local state is empty between calls, so a per-thread instance suffices and merging or
 * splitting regions cannot disturb it. Region-lifetime state is the opposite: pending block events,
 * the entity section index, scheduled ticks. It persists, it belongs to a specific area, and when
 * the partition changes underneath it, it has to change with it. A region that absorbs another must
 * take over its state; a region that splits must hand each half the part that belongs to it.
 * <p>
 * Getting that wrong does not produce a crash. It produces entities that vanish, block events that
 * never fire, scheduled ticks that run in the wrong place — damage that surfaces long after the
 * merge that caused it. Which is why migration is expressed as an obligation on the type rather
 * than something each call site remembers to do.
 *
 * <h2>When migration runs</h2>
 * Only from the regionizer, at a point where no region is ticking. Under the stage-1 barrier that
 * is the level-wide phase, where the tick thread holds a claim covering everything and every worker
 * has finished. Implementations therefore need no synchronisation of their own — they are the sole
 * accessor for the duration.
 *
 * @param <T> the per-region value
 */
public abstract class RegionizedState<T> {
    private static final List<RegionizedState<?>> REGISTRY = new ArrayList<>();

    private final int index;

    protected RegionizedState() {
        synchronized (REGISTRY) {
            this.index = REGISTRY.size();
            REGISTRY.add(this);
        }
    }

    /**
     * {@return a fresh value for a region that does not have one yet}
     */
    protected abstract T create(Region region);

    /**
     * Folds {@code from} into {@code into} because the region owning {@code from} was absorbed.
     * <p>
     * Always safe in the sense that the survivor owns a superset of what the absorbed region did:
     * nothing needs to be re-keyed, only moved.
     */
    protected abstract void mergeInto(T from, T into);

    /**
     * Redistributes {@code source} after its region was cut into pieces.
     * <p>
     * The section-to-region mapping is already updated when this runs, so an implementation asks
     * {@code ownerOf} where each of its entries now belongs and moves anything that no longer
     * belongs here into {@link #get(Region)} of the new owner. Entries whose owner is still this
     * region stay put.
     *
     * @param ownerOf maps a section key to the region that owns it now, or {@code null} if the
     *                section is no longer live at all
     */
    protected abstract void split(T source, Region sourceRegion, LongFunction<Region> ownerOf);

    /**
     * Discards whatever {@code value} holds for a section that has left the partition.
     * <p>
     * The third migration event, and the one that is easy to forget because omitting it breaks
     * nothing visibly: merge and split both move entries between live regions, so state for a
     * section that simply stops existing is never reconsidered and stays forever. It was a test
     * that surfaced this, not a server run — the symptom is a slow leak and stale answers, not a
     * crash.
     */
    protected abstract void sectionRetired(T value, long section);

    /**
     * Fills in whatever {@code value} should already hold for a section that has just entered the
     * partition.
     *
     * <h2>Why this one has a default and {@link #sectionRetired} does not</h2>
     * For almost every state, ground the partition has never seen holds nothing: block events,
     * scheduled ticks and random state all begin when something happens there, so a new section
     * starts empty and doing nothing is the correct migration. The exception is state whose contents
     * are <i>derived from outside the region</i> — the watcher index is the whole of "who can see
     * this section", and the answer exists in the players' tracking views before the section does.
     * <p>
     * That distinction was found the hard way. The index skipped sections outside the partition, as
     * it must, but nothing ever revisited them once the partition grew, so a player kept a permanent
     * hole in their visibility for ground they had been standing next to when they joined. The
     * shadow caught it on its first real comparison; nothing else would have.
     *
     * @param value   the region's value
     * @param section the section that has just been adopted
     */
    protected void sectionAdopted(T value, long section) {}

    /**
     * {@return this state's value for {@code region}, creating it on first use}
     */
    @SuppressWarnings("unchecked")
    public T get(Region region) {
        Object existing = region.state(this.index);
        if (existing == null) {
            T created = this.create(region);
            region.setState(this.index, created);
            return created;
        }

        return (T) existing;
    }

    // -- called by the regionizer ---------------------------------------------------------------

    @SuppressWarnings("unchecked")
    static void migrateOnMerge(Region absorbed, Region survivor) {
        List<RegionizedState<?>> registry = snapshot();
        for (RegionizedState<?> state : registry) {
            Object from = absorbed.state(state.index);
            if (from != null) {
                ((RegionizedState<Object>) state).mergeInto(from, state.get(survivor));
                absorbed.setState(state.index, null);
            }
        }
    }

    @SuppressWarnings("unchecked")
    static void migrateOnSplit(Region source, LongFunction<Region> ownerOf) {
        List<RegionizedState<?>> registry = snapshot();
        for (RegionizedState<?> state : registry) {
            Object value = source.state(state.index);
            if (value != null) {
                ((RegionizedState<Object>) state).split(value, source, ownerOf);
            }
        }
    }

    @SuppressWarnings("unchecked")
    static void migrateOnAdopt(Region owner, long section) {
        for (RegionizedState<?> state : snapshot()) {
            // get(), not state(): a region that has never been asked for this state has no value
            // yet, and the section still needs seeding. Retire can skip a missing value because
            // there is nothing to discard; adoption cannot.
            ((RegionizedState<Object>) state).sectionAdopted(state.get(owner), section);
        }
    }

    @SuppressWarnings("unchecked")
    static void migrateOnRetire(Region owner, long section) {
        for (RegionizedState<?> state : snapshot()) {
            Object value = owner.state(state.index);
            if (value != null) {
                ((RegionizedState<Object>) state).sectionRetired(value, section);
            }
        }
    }

    static int registeredCount() {
        return snapshot().size();
    }

    private static List<RegionizedState<?>> snapshot() {
        synchronized (REGISTRY) {
            return List.copyOf(REGISTRY);
        }
    }
}
