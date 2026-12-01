/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongFunction;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.RegionizedState;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.jetbrains.annotations.Nullable;

/**
 * Pending block events, one queue per region.
 *
 * <h2>The first genuinely region-lifetime structure since the entity section index</h2>
 * Everything since has been either tick-local (empty between calls, so a per-thread instance
 * suffices) or an identity index (level-wide by nature, so it stays shared and is made safe). This
 * one is neither. A block event is queued by a piston, a note block or a chest when it acts, and it
 * is drained on a later tick — it outlives the tick that created it, and it belongs to a specific
 * block. That is exactly the shape {@link RegionizedState} exists for, and it is the shape whose
 * migration is not a formality: when the partition changes, these have to change with it.
 * <p>
 * Getting migration wrong here does not crash. A piston stays half-extended, a note block never
 * sounds, a chest lid stays open forever — damage that surfaces long after the merge that caused
 * it, which is why the churn test matters more than the server run.
 *
 * <h2>Deduplication survives partitioning for free</h2>
 * Vanilla uses a linked <i>set</i>, so an identical event queued twice in one tick fires once. An
 * event belongs to exactly one region, because it belongs to exactly one block position, so
 * per-region dedup and level-wide dedup are the same thing. Nothing is weakened by the split.
 *
 * <h2>Order</h2>
 * Insertion order is preserved within a region, which is what pistons in a chain depend on. Order
 * <i>between</i> regions is not defined, and was never observable: two events in different regions
 * concern blocks at least a region apart.
 */
public final class RegionizedBlockEvents {
    /**
     * One region's share: what is queued, and what could not run this tick.
     */
    private static final class Bucket {
        private final ObjectLinkedOpenHashSet<BlockEventData> pending = new ObjectLinkedOpenHashSet<>();

        private final List<BlockEventData> reschedule = new ArrayList<>(64);
    }

    /**
     * Events queued for a region other than the one the caller holds.
     * <p>
     * Should be zero, and is worth counting rather than assuming. The merge radius guarantees that
     * everything a region can reach during its tick is its own, so an event landing elsewhere means
     * something already wrote a block it does not own — which the ownership checks report at the
     * write, one step earlier than here. A non-zero number is therefore a corroborating symptom, not
     * a new defect, and it is also the only situation in which two threads could touch one bucket.
     */
    private static final LongAdder CROSS_REGION_QUEUED = new LongAdder();

    /** Events discarded because the ground they name left the partition. */
    private static final LongAdder DROPPED_ON_RETIRE = new LongAdder();

    private final ResourceKey<Level> dimension;

    private final RegionizedState<Bucket> state;

    /** For ground no region claims — the same fallback the other regionised state keeps. */
    private final Bucket unpartitioned = new Bucket();

    private final List<BlockEventData> rescheduleView;

    @Nullable
    private ThreadedRegionizer regionizer;

    public RegionizedBlockEvents(ResourceKey<Level> dimension) {
        this.dimension = dimension;
        this.rescheduleView = new RegionDispatchingList<>(() -> this.current().reschedule);
        this.state = new RegionizedState<>() {
            @Override
            protected Bucket create(Region region) {
                return new Bucket();
            }

            @Override
            protected void mergeInto(Bucket from, Bucket into) {
                // Append, never interleave. The survivor's queue keeps its order and the absorbed
                // region's keeps its own behind it; a linked set adds at the tail, so this is the
                // FIFO-preserving move and not merely a set union.
                into.pending.addAll(from.pending);
                into.reschedule.addAll(from.reschedule);
                from.pending.clear();
                from.reschedule.clear();
            }

            @Override
            protected void split(Bucket source, Region sourceRegion, LongFunction<Region> ownerOf) {
                // The section-to-region map is already updated, so each event can simply be asked
                // where its block lives now. Rebuilt rather than edited in place, because removing
                // from the middle of a linked set while iterating it is how order gets lost.
                ObjectLinkedOpenHashSet<BlockEventData> staying = new ObjectLinkedOpenHashSet<>();
                for (BlockEventData event : source.pending) {
                    Region owner = ownerOf.apply(RegionSections.fromBlock(event.pos()));
                    if (owner == null || owner == sourceRegion) {
                        staying.add(event);
                    } else {
                        this.get(owner).pending.add(event);
                    }
                }

                source.pending.clear();
                source.pending.addAll(staying);

                List<BlockEventData> rescheduleStaying = new ArrayList<>(source.reschedule.size());
                for (BlockEventData event : source.reschedule) {
                    Region owner = ownerOf.apply(RegionSections.fromBlock(event.pos()));
                    if (owner == null || owner == sourceRegion) {
                        rescheduleStaying.add(event);
                    } else {
                        this.get(owner).reschedule.add(event);
                    }
                }

                source.reschedule.clear();
                source.reschedule.addAll(rescheduleStaying);
            }

            @Override
            protected void sectionRetired(Bucket value, long section) {
                // A deliberate, bounded deviation from vanilla, recorded rather than glossed over.
                // Vanilla keeps an event for unloaded ground queued forever, because
                // shouldTickBlocksAt refuses it and it is rescheduled every tick. Here the ground
                // has left the partition, so keeping the event would leave it in a region that no
                // longer owns the block it names - and if that section came back under a different
                // owner, the event would fire under the wrong claim. Dropping is the only outcome
                // that cannot be wrong about ownership, and the count makes it visible.
                DROPPED_ON_RETIRE.add(removeInSection(value.pending, section));
                DROPPED_ON_RETIRE.add(removeInSection(value.reschedule, section));
            }
        };
    }

    private static int removeInSection(Collection<BlockEventData> events, long section) {
        int before = events.size();
        events.removeIf(event -> RegionSections.fromBlock(event.pos()) == section);
        return before - events.size();
    }

    // -- the queue, as ServerLevel uses it ------------------------------------------------------

    /**
     * Queues {@code event} with whoever owns the block it names.
     */
    public boolean add(BlockEventData event) {
        return this.bucketFor(event.pos()).pending.add(event);
    }

    /**
     * Puts a region's rescheduled events back, at the end of its own pass.
     */
    public boolean addAll(Collection<? extends BlockEventData> events) {
        boolean changed = false;
        for (BlockEventData event : events) {
            changed |= this.bucketFor(event.pos()).pending.add(event);
        }

        return changed;
    }

    /**
     * {@return the list {@code blockEventsToReschedule} resolves to} One instance for the level,
     * pointing at whichever region's list the current claim belongs to.
     */
    public List<BlockEventData> rescheduleList() {
        return this.rescheduleView;
    }

    /**
     * Drops every queued event matching {@code filter}, across all regions.
     */
    public void removeIf(Predicate<? super BlockEventData> filter) {
        this.unpartitioned.pending.removeIf(filter);
        for (Region region : this.regionizer().regions()) {
            this.state.get(region).pending.removeIf(filter);
        }
    }

    /**
     * Takes everything queued and hands it back as one pass per region.
     * <p>
     * Each queue is emptied here rather than while its pass runs, which keeps the behaviour the
     * previous slice already established: an event queued by another event is picked up on the next
     * tick, not the current one. Vanilla drains with a {@code removeFirst} loop and so does pick up
     * cascades within the same pass; that difference predates this change and is left alone rather
     * than silently altered again.
     */
    public List<net.neoforged.neoforge.tessera.tick.RegionTickLoop.Group<BlockEventData>> drain() {
        List<net.neoforged.neoforge.tessera.tick.RegionTickLoop.Group<BlockEventData>> passes = new ArrayList<>();
        for (Region region : this.regionizer().regions()) {
            List<BlockEventData> drained = drain(this.state.get(region));
            if (!drained.isEmpty()) {
                passes.add(net.neoforged.neoforge.tessera.tick.RegionTickLoop.group(region, drained));
            }
        }

        List<BlockEventData> unowned = drain(this.unpartitioned);
        if (!unowned.isEmpty()) {
            passes.add(net.neoforged.neoforge.tessera.tick.RegionTickLoop.group(null, unowned));
        }

        return passes;
    }

    private static List<BlockEventData> drain(Bucket bucket) {
        if (bucket.pending.isEmpty()) {
            return List.of();
        }

        List<BlockEventData> drained = new ArrayList<>(bucket.pending.size());
        while (!bucket.pending.isEmpty()) {
            drained.add(bucket.pending.removeFirst());
        }

        return drained;
    }

    /**
     * {@return how many events are queued across every region} Diagnostics and tests.
     */
    public int size() {
        int total = this.unpartitioned.pending.size();
        for (Region region : this.regionizer().regions()) {
            total += this.state.get(region).pending.size();
        }

        return total;
    }

    /**
     * {@return the events queued for {@code region}, in order} Tests only; the production path never
     * looks into another region's queue.
     */
    public List<BlockEventData> queuedIn(Region region) {
        return List.copyOf(this.state.get(region).pending);
    }

    public static long crossRegionQueued() {
        return CROSS_REGION_QUEUED.sum();
    }

    public static long droppedOnRetire() {
        return DROPPED_ON_RETIRE.sum();
    }

    // -- routing ---------------------------------------------------------------------------------

    private Bucket current() {
        RegionContext context = TickThread.currentContext();
        if (context == null || context.region().isLevelWide()) {
            return this.unpartitioned;
        }

        return this.state.get(context.region());
    }

    private Bucket bucketFor(BlockPos pos) {
        long section = RegionSections.fromBlock(pos);

        RegionContext context = TickThread.currentContext();
        if (context != null && !context.region().isLevelWide()) {
            if (context.region().covers(this.dimension, section)) {
                return this.state.get(context.region());
            }

            CROSS_REGION_QUEUED.increment();
        }

        Region owner = this.regionizer().regionAt(section);
        return owner == null ? this.unpartitioned : this.state.get(owner);
    }

    private ThreadedRegionizer regionizer() {
        ThreadedRegionizer resolved = this.regionizer;
        if (resolved == null) {
            resolved = Tessera.regionizerFor(this.dimension);
            this.regionizer = resolved;
        }

        return resolved;
    }
}
