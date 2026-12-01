/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import java.util.function.LongFunction;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionizedState;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;

/**
 * The tie-breaker that orders scheduled ticks, counted per region.
 *
 * <h2>What it is for</h2>
 * A scheduled block or fluid tick is ordered by its target tick, then its priority, then by this
 * counter — which exists purely so that two ticks agreeing on the first two still run in the order
 * they were scheduled. Vanilla gets that from one {@code long++} per level, which under parallelism
 * is several region threads incrementing one field: increments are lost, and two ticks come out
 * holding the same tie-breaker.
 *
 * <h2>Why not an atomic</h2>
 * An {@code AtomicLong} would be correct and is the obvious reach. It would also put a contended
 * cache line on {@code schedule()}, which a redstone-heavy area hits thousands of times a tick, and
 * that is the shape of sharing this engine exists to not have. The ordering it would buy is
 * ordering between regions, which is meaningless anyway: two ticks in different regions run on
 * different threads under different claims, and nothing promises anything about their relative
 * order.
 *
 * <h2>The high-water mark</h2>
 * What does matter is that a region's own numbers keep climbing, including across the partition
 * changing underneath it. A region created next to one that has been counting for ten minutes must
 * not restart at zero, or its new ticks would sort ahead of ticks already pending on ground it just
 * inherited. So a new region starts at the level-wide mark, and that mark only ever moves in the
 * global phase — from the level-wide counter's own increments, and from the three migration events,
 * all of which run with no region ticking. Nothing on the hot path writes shared state, which is
 * the whole point: no atomic, no lock, and still monotone where monotonicity is observable.
 *
 * <h2>Accepted, and small</h2>
 * Two regions can hand out the same number, and after a merge their pending ticks can carry equal
 * tie-breakers into one region. When that happens, two ticks with the same target tick and the same
 * priority run in an unspecified order relative to each other. That is the same class of change as
 * entities being ticked region by region rather than in insertion order, already accepted, and it
 * cannot affect ticks that differ in target tick or priority — which is every case where vanilla
 * makes a promise worth keeping.
 */
public final class RegionizedSubTickCounter {
    private final RegionizedState<long[]> state;

    /**
     * The counter used when no region is held, and the seed for regions that come into existence.
     * <p>
     * Written only while a level-wide claim is held or during migration — both the global phase —
     * so it needs no synchronization despite being read by every region that is created.
     */
    private long levelWide;

    public RegionizedSubTickCounter() {
        this.state = new RegionizedState<>() {
            @Override
            protected long[] create(Region region) {
                return new long[] { RegionizedSubTickCounter.this.levelWide };
            }

            @Override
            protected void mergeInto(long[] from, long[] into) {
                // The survivor inherits the absorbed region's ground, and pending ticks on it carry
                // the absorbed counter's numbers. Continuing from the higher of the two is what
                // keeps the survivor's future ticks sorting after everything it just took on.
                into[0] = Math.max(into[0], from[0]);
                RegionizedSubTickCounter.this.raise(into[0]);
            }

            @Override
            protected void split(long[] source, Region sourceRegion, LongFunction<Region> ownerOf) {
                // Nothing to redistribute — a counter belongs to no section in particular. What
                // matters is that the regions about to be created seed above the source, and they
                // read the mark when they are first used, which is after this runs.
                RegionizedSubTickCounter.this.raise(source[0]);
            }

            @Override
            protected void sectionRetired(long[] value, long section) {
                RegionizedSubTickCounter.this.raise(value[0]);
            }
        };
    }

    /**
     * {@return the next tie-breaker, as {@code subTickCount++} would have}
     */
    public long next() {
        RegionContext context = TickThread.currentContext();
        if (context != null && !context.region().isLevelWide()) {
            long[] counter = this.state.get(context.region());
            return counter[0]++;
        }

        return this.levelWide++;
    }

    /**
     * {@return the level-wide mark new regions currently seed from} Diagnostics and tests.
     */
    public long highWaterMark() {
        return this.levelWide;
    }

    private void raise(long value) {
        if (value > this.levelWide) {
            this.levelWide = value;
        }
    }
}
