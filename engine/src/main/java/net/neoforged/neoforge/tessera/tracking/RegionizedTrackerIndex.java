/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.tracking;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongFunction;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.RegionizedState;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;

/**
 * Which watchers cover which ground, held as region-lifetime state keyed by position.
 *
 * <h2>What this is for</h2>
 * {@code ChunkMap.TrackedEntity.seenBy} is the weakest of the engine's bounded exceptions: a plain
 * identity set, level-wide, maintained by a sweep of every tracked entity against every player each
 * tick, and safe only because the barrier happens to keep level-wide phases exclusive of region
 * ticks. Nothing enforces that.
 * <p>
 * The fix is not to enforce it harder — it is to stop the state being level-wide. Ownership can
 * split anything keyed by <i>position</i>, because a region is an area. So the question "who can see
 * this entity" becomes "who watches the section this entity is in", and the answer lives in the
 * region that owns that section, readable under that region's claim on that region's thread. That
 * moves {@code seenBy} out of the bounded-exception list and into the second row of the taxonomy —
 * region-lifetime, position-keyed, migrated on merge and split.
 * <p>
 * The idea is VMP's {@code AreaMap}, rewritten rather than ported: an incremental index that fires
 * on transitions instead of a sweep that recomputes everything. VMP is a Fabric mod and none of its
 * code is loaded; only the concept survives the translation.
 *
 * <h2>What this deliberately does not do yet</h2>
 * Nothing calls it. No vanilla call site is touched, no packet is sent, {@code seenBy} is untouched.
 * Migration is the half that cannot be verified by reading it, so it is built and tested on its own
 * first; wiring it to the tracker is a later step and needs the shadow-mode comparison against
 * vanilla's sweep described in {@code ASSIMILATION_02_VMP.md} §4.
 *
 * <h2>Ownership of writes</h2>
 * A watcher covers a square of sections that may span several regions, so a write is not necessarily
 * a single region's business. {@link #addWatcher} and friends therefore report what they touched
 * per region rather than assuming the caller may touch all of it; routing the foreign part through
 * the owning region's inbox is the caller's job, exactly as the navigation routing does. Reads are
 * always a single section and therefore always a single region.
 *
 * @param <W> the watcher type; {@code ServerPlayer} in the real instantiation, and something
 *            trivially constructible in the tests, which is the point of it being a parameter
 */
public final class RegionizedTrackerIndex<W> {
    private final ThreadedRegionizer regionizer;

    /**
     * Answers "who already watches this section" for ground that has just entered the partition.
     *
     * <h2>Why the index cannot answer this itself</h2>
     * {@link #addWatcher} skips sections the partition does not cover, and must: adopting from
     * whichever thread is moving a watcher would merge regions outside the global phase. The
     * consequence is that a watcher covering ground that is still loading is silently dropped, and
     * nothing revisits it — the section arrives later and stays empty for as long as the watcher
     * lives. Measured on ATM10 as a player joining and permanently losing two sections of visibility
     * around their spawn point; the tracker shadow caught it on its first real comparison.
     * <p>
     * The answer exists outside the index, in whatever maintains the watchers — a tracking view, in
     * production. So the index asks rather than guesses, and a caller that has no such source passes
     * nothing and gets the previous behaviour.
     */
    private final LongFunction<? extends Iterable<W>> watchersOfNewGround;

    private final LongAdder transitions = new LongAdder();
    private final LongAdder merged = new LongAdder();
    private final LongAdder splitMoves = new LongAdder();
    private final LongAdder retired = new LongAdder();
    private final LongAdder orphaned = new LongAdder();
    private final LongAdder seeded = new LongAdder();

    private final RegionizedState<SectionWatchers<W>> state = new RegionizedState<>() {
        @Override
        protected SectionWatchers<W> create(Region region) {
            return new SectionWatchers<>();
        }

        @Override
        protected void mergeInto(SectionWatchers<W> from, SectionWatchers<W> into) {
            merged.add(from.sectionCount());
            into.mergeFrom(from);
        }

        /**
         * Redistributes after a split. The section-to-region mapping is already updated when this
         * runs, so each section is simply asked where it belongs now.
         */
        @Override
        protected void split(SectionWatchers<W> source, Region sourceRegion, LongFunction<Region> ownerOf) {
            LongSet held = source.sections();
            for (LongIterator iterator = held.iterator(); iterator.hasNext();) {
                long section = iterator.nextLong();
                Region owner = ownerOf.apply(section);

                if (owner == sourceRegion) {
                    continue;
                }

                if (owner == null) {
                    // The section left the partition in the same operation that split the region.
                    // Dropping is correct — there is no region to own it and no ground to watch —
                    // but it is counted, because a large number here means ground is being unloaded
                    // under watchers and that is worth seeing rather than inferring.
                    source.retire(section);
                    orphaned.increment();
                    continue;
                }

                source.moveSectionTo(section, RegionizedTrackerIndex.this.state.get(owner));
                splitMoves.increment();
            }
        }

        @Override
        protected void sectionRetired(SectionWatchers<W> value, long section) {
            retired.increment();
            value.retire(section);
        }

        /**
         * Seeds ground that has just entered the partition with the watchers that already cover it.
         * <p>
         * Writes straight into the payload rather than going back through {@link #addWatcher}: this
         * runs inside {@code addSection}, and re-entering the index would have it consult the very
         * partition that is mid-change.
         */
        @Override
        protected void sectionAdopted(SectionWatchers<W> value, long section) {
            for (W watcher : RegionizedTrackerIndex.this.watchersOfNewGround.apply(section)) {
                if (value.add(section, watcher)) {
                    seeded.increment();
                }
            }
        }
    };

    /**
     * Creates an index that leaves newly adopted ground empty.
     * <p>
     * Correct only when nothing watches ground before the partition sees it, which is true in tests
     * that drive the partition themselves and false for anything fed by a tracking view. Production
     * wants {@link #RegionizedTrackerIndex(ThreadedRegionizer, LongFunction)}.
     */
    public RegionizedTrackerIndex(ThreadedRegionizer regionizer) {
        this(regionizer, section -> List.of());
    }

    /**
     * @param watchersOfNewGround asked, for each section entering the partition, which watchers
     *                            already cover it — see the field of the same name
     */
    public RegionizedTrackerIndex(
            ThreadedRegionizer regionizer, LongFunction<? extends Iterable<W>> watchersOfNewGround) {
        this.regionizer = regionizer;
        this.watchersOfNewGround = watchersOfNewGround;
    }

    // --- reads ---------------------------------------------------------------------------------

    /**
     * {@return the watchers covering {@code section}}
     * <p>
     * A pure read of the partition — {@code regionAt}, never {@code adopt}. {@code adopt} extends
     * the partition on a miss and reaches a merge, which is a structural change and legal only in
     * the global phase; this is called from region ticks. Ground the partition has not seen has no
     * watchers by definition, so the empty answer is also the correct one.
     */
    public Set<W> watchersOf(long section) {
        Region owner = this.regionizer.regionAt(section);
        return owner == null ? Set.of() : this.state.get(owner).watchersOf(section);
    }

    /** {@return the watchers covering the section containing chunk {@code (chunkX, chunkZ)}} */
    public Set<W> watchersOfChunk(int chunkX, int chunkZ) {
        return this.watchersOf(RegionSections.fromChunk(chunkX, chunkZ));
    }

    // --- writes --------------------------------------------------------------------------------

    /**
     * Adds {@code watcher} to every section within {@code radius} sections of {@code centre}.
     *
     * @return how many sections actually gained it
     */
    public int addWatcher(W watcher, long centre, int radius) {
        return this.forEachSectionAround(centre, radius, (owner, section) -> this.state.get(owner).add(section, watcher));
    }

    /**
     * Brings the sections {@code watcher} covers in line with {@code wanted}.
     *
     * <h2>Why nothing is passed in but the target</h2>
     * An earlier version took the caller's record of what the watcher covered and removed the
     * difference. That record was a second source of truth and it produced two defects on ATM10
     * within an hour: a section it did not know about could never be removed, and the write that
     * would have taught it ran from a region worker into a plain {@code HashMap}. The index already
     * knows where a watcher watches, so it is asked rather than told.
     *
     * <h2>Why removal is derived and addition is not a difference</h2>
     * Removal comes from {@link SectionWatchers#sectionsOf}, one lookup per region, so it sees
     * everything the index holds however it got there — including ground seeded on adoption. The
     * cost is O(regions) plus the sections this watcher actually holds, which its view bounds; it is
     * never a scan. Addition offers <b>every</b> wanted section rather than only the new ones,
     * because {@link #addWatcher} skips ground the partition has not adopted yet: a section can be
     * wanted and absent at the same time, and a difference-only loop would never offer it again.
     *
     * @param watcher the watcher whose coverage is being brought up to date
     * @param wanted  the sections it should cover now
     * @return how many section memberships changed
     */
    public int reconcileWatcher(W watcher, LongSet wanted) {
        int changed = 0;

        // Removal, asked of the index rather than of a record the caller keeps. Each payload answers
        // "where does this watcher watch" from its reverse map in one lookup, so the cost is
        // O(regions) plus the sections this watcher actually holds — bounded by its view — and never
        // a scan over the index.
        for (Region region : this.regionizer.regions()) {
            SectionWatchers<W> payload = this.state.get(region);
            LongSet held = payload.sectionsOf(watcher);
            for (LongIterator iterator = held.iterator(); iterator.hasNext();) {
                long section = iterator.nextLong();
                if (!wanted.contains(section) && payload.remove(section, watcher)) {
                    changed++;
                }
            }
        }

        for (LongIterator iterator = wanted.iterator(); iterator.hasNext();) {
            changed += this.addWatcher(watcher, iterator.nextLong(), 0);
        }

        this.transitions.add(changed);
        return changed;
    }

    /**
     * Removes {@code watcher} from every section within {@code radius} sections of {@code centre}.
     *
     * @return how many sections actually lost it
     */
    public int removeWatcher(W watcher, long centre, int radius) {
        return this.forEachSectionAround(centre, radius, (owner, section) -> this.state.get(owner).remove(section, watcher));
    }

    /**
     * Moves {@code watcher} from one centre to another, touching only the sections that changed.
     * <p>
     * This is the whole reason the index exists. Vanilla recomputes visibility by sweeping; here a
     * player stepping one section east costs the difference between two squares — one column added,
     * one column dropped — instead of a rescan. A move that does not cross a section boundary costs
     * nothing at all, which is the overwhelming majority of ticks.
     *
     * @return how many section memberships changed
     */
    public int moveWatcher(W watcher, long from, long to, int radius) {
        if (from == to) {
            return 0;
        }

        int changed = 0;
        int fromX = RegionSections.sectionX(from);
        int fromZ = RegionSections.sectionZ(from);
        int toX = RegionSections.sectionX(to);
        int toZ = RegionSections.sectionZ(to);

        // Left the old square and not in the new one.
        for (int x = fromX - radius; x <= fromX + radius; x++) {
            for (int z = fromZ - radius; z <= fromZ + radius; z++) {
                if (Math.abs(x - toX) <= radius && Math.abs(z - toZ) <= radius) {
                    continue;
                }
                Region owner = this.regionizer.regionAt(RegionSections.asLong(x, z));
                if (owner != null && this.state.get(owner).remove(RegionSections.asLong(x, z), watcher)) {
                    changed++;
                }
            }
        }

        // Entered the new square and was not in the old one.
        for (int x = toX - radius; x <= toX + radius; x++) {
            for (int z = toZ - radius; z <= toZ + radius; z++) {
                if (Math.abs(x - fromX) <= radius && Math.abs(z - fromZ) <= radius) {
                    continue;
                }
                Region owner = this.regionizer.regionAt(RegionSections.asLong(x, z));
                if (owner != null && this.state.get(owner).add(RegionSections.asLong(x, z), watcher)) {
                    changed++;
                }
            }
        }

        this.transitions.add(changed);
        return changed;
    }

    private interface SectionAction {
        boolean apply(Region owner, long section);
    }

    private int forEachSectionAround(long centre, int radius, SectionAction action) {
        int centreX = RegionSections.sectionX(centre);
        int centreZ = RegionSections.sectionZ(centre);
        int changed = 0;

        for (int x = centreX - radius; x <= centreX + radius; x++) {
            for (int z = centreZ - radius; z <= centreZ + radius; z++) {
                long section = RegionSections.asLong(x, z);
                Region owner = this.regionizer.regionAt(section);
                // Sections outside the partition are skipped rather than adopted: there is no ground
                // there to watch, and adopting would merge regions from whichever thread happens to
                // be moving a player.
                if (owner != null && action.apply(owner, section)) {
                    changed++;
                }
            }
        }

        this.transitions.add(changed);
        return changed;
    }

    // --- telemetry -----------------------------------------------------------------------------

    /** {@return section memberships gained or lost} */
    public long transitions() {
        return this.transitions.sum();
    }

    /**
     * {@return sections folded into a survivor by a merge}
     * <p>
     * Read together with {@link #splitMoves()}. Both must be non-zero before the index is believed:
     * a migration path that has never run is a migration path that does not work, and merges and
     * splits need ground to be loaded and unloaded under load before either fires.
     */
    public long merged() {
        return this.merged.sum();
    }

    /** {@return sections handed to a new owner by a split} */
    public long splitMoves() {
        return this.splitMoves.sum();
    }

    /** {@return sections dropped because they left the partition} */
    public long retired() {
        return this.retired.sum();
    }

    /** {@return sections dropped during a split because no region owned them any more} */
    public long orphaned() {
        return this.orphaned.sum();
    }

    /**
     * {@return watcher memberships filled in for ground that entered the partition already watched}
     * <p>
     * Zero on a running server with players is the signature of the defect this exists for: it means
     * ground keeps arriving under watchers and nothing is filling it in. Read it the way
     * {@code posted}/{@code applied} are read elsewhere — as the counter that says the mechanism was
     * reached, not merely present.
     */
    public long seeded() {
        return this.seeded.sum();
    }

    /** {@return the watcher payload for {@code region}; for tests and assertions} */
    public SectionWatchers<W> payload(Region region) {
        return this.state.get(region);
    }
}
