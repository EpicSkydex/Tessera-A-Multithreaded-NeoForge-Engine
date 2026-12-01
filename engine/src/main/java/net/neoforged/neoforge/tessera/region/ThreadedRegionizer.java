/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.region;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Partitions one level into regions and keeps that partition correct as the world loads and
 * unloads around it.
 *
 * <h2>The invariant</h2>
 * <b>Any two sections within {@link RegionSections#MERGE_RADIUS} of each other belong to the same
 * region.</b> Everything here exists to maintain that one statement.
 * <p>
 * It is what makes ownership meaningful rather than decorative. An entity ticking near the edge of
 * its section reaches into neighbouring sections constantly — a block it reads, a mob it targets,
 * an explosion it sets off. If a neighbouring section could belong to a different region, every one
 * of those ordinary interactions would be a thread touching state it does not own. Guaranteeing
 * that neighbours share an owner turns "don't touch other regions" from a rule that entities would
 * violate continuously into one they satisfy without knowing the rule exists.
 * <p>
 * The consequence is deliberate and worth stating plainly: regions grow to swallow whatever is
 * connected. A large contiguous build, a long rail network, a sprawling factory — all of it ends up
 * on one thread. That is the trade being made. A design that split them would be faster right up
 * until it corrupted them.
 *
 * <h2>Merging and splitting</h2>
 * Adding a section absorbs every region within the merge radius into one. Removing a section can
 * disconnect what remains, so the region is re-examined and split into its connected components.
 * Both happen only at safe points, while nothing is ticking the affected regions.
 * <p>
 * A split is deferred while the region has undelivered mail. Messages are opaque, so there is no
 * way to decide which half of a split a pending message belongs to; waiting until the inbox has
 * drained sidesteps the question entirely, and costs at most a tick. Merging has no such problem,
 * because the survivor owns a superset of what it absorbed.
 *
 * <h2>Threading</h2>
 * Not yet synchronized. All mutation currently happens on the server thread at level tick
 * boundaries. When regions begin ticking in parallel this class gains a single lock — the only
 * global lock in the engine — taken exclusively at region tick boundaries and never while running
 * region logic or mod code. One lock, held at one kind of moment, cannot participate in a cycle.
 */
public final class ThreadedRegionizer {
    private static final Logger LOGGER = LogUtils.getLogger();

    private final ResourceKey<Level> dimension;

    /** Every live section, mapped to its owner. The authoritative answer to "who owns this". */
    private final Long2ObjectOpenHashMap<Region> sectionToRegion = new Long2ObjectOpenHashMap<>();

    private final Set<Region> regions = new ObjectOpenHashSet<>();

    /**
     * How many loaded chunks each section still holds.
     * <p>
     * A section spans {@code (1 << SHIFT)^2} chunks, so it outlives any single one of them. Without
     * this count, unloading one chunk would retire a section its neighbours are still using, and
     * the partition would tear itself apart under ordinary player movement.
     */
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap chunksPerSection = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();

    /** Chunks currently counted, so add and remove are both idempotent. */
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet liveChunks = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

    private long merges;
    private long splits;
    private long regionsCreated;
    private long splitsDeferred;
    private long adoptions;

    /**
     * Sections brought into and taken out of the partition over the run.
     * <p>
     * A pair, because either alone is unreadable. The partition growing is normal; the partition
     * growing and never shrinking is a leak, and it looks identical to a busy server until someone
     * subtracts. Three attempts at the split test failed against a partition whose section count
     * only ever rose - 99, 109, 112, 115 - while the chunks underneath it demonstrably unloaded.
     */
    private long sectionsAdded;

    private long sectionsRemoved;

    /**
     * Adoptions split by which call site asked for them.
     * <p>
     * Concurrent because {@code addSection} is reachable from a region tick — the partition reports
     * {@code adopted from tick} — and a plain map written from a worker is a defect this project has
     * already paid for once, in the tracker index's watcher record.
     */
    private final java.util.Map<String, java.util.concurrent.atomic.LongAdder> adoptionsByReason = new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.Set<String> reportedAdoptions = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public ThreadedRegionizer(ResourceKey<Level> dimension) {
        this.dimension = dimension;
    }

    public ResourceKey<Level> dimension() {
        return this.dimension;
    }

    /**
     * {@return the region owning {@code section}, or {@code null} if that section is not live}
     */
    @Nullable
    public Region regionAt(long section) {
        return this.sectionToRegion.get(section);
    }

    public int regionCount() {
        return this.regions.size();
    }

    public int sectionCount() {
        return this.sectionToRegion.size();
    }

    public Set<Region> regions() {
        return this.regions;
    }

    // -- chunk lifecycle -----------------------------------------------------------------------

    /**
     * Records that a chunk became live, bringing its section into the partition if it is the first.
     * <p>
     * Idempotent. The partition is fed both from chunk lifecycle events and, as a backstop, from
     * the tick loop when it meets ground nobody claims — so the same chunk can be announced twice
     * and must not be counted twice.
     *
     * @return whether this call actually brought a new chunk in
     */
    public boolean addChunk(int chunkX, int chunkZ) {
        if (!this.liveChunks.add(net.minecraft.world.level.ChunkPos.asLong(chunkX, chunkZ))) {
            return false;
        }

        long section = RegionSections.fromChunk(chunkX, chunkZ);
        if (this.chunksPerSection.addTo(section, 1) == 0) {
            this.addSection(section);
        }

        return true;
    }

    /**
     * Records that a chunk went away, retiring its section once it holds no more.
     * <p>
     * Idempotent for the same reason as {@link #addChunk}: an unload for a chunk that was never
     * counted must not decrement a section its neighbours still occupy.
     */
    public void removeChunk(int chunkX, int chunkZ) {
        if (!this.liveChunks.remove(net.minecraft.world.level.ChunkPos.asLong(chunkX, chunkZ))) {
            return;
        }

        long section = RegionSections.fromChunk(chunkX, chunkZ);
        if (this.chunksPerSection.addTo(section, -1) <= 1) {
            this.chunksPerSection.remove(section);
            this.removeSection(section);
        }
    }

    /**
     * Brings the section covering a block position into the partition if nothing owns it yet.
     * <p>
     * The partition was originally fed only from {@code ChunkEvent}, which was wrong in a way worth
     * recording: those events are mod-visible, and a modpack that replaces the chunk IO pipeline
     * simply stops announcing some of its chunks. The result was a partition that had drifted away
     * from the world the tick loop was actually ticking — two thirds of entity ticks were landing on
     * ground no region claimed, which silently hollows out every ownership guarantee built on it.
     * <p>
     * The partition must therefore be derivable from what is genuinely being ticked, not from a
     * notification anyone can intercept. This is that backstop.
     *
     * <h2>What it admits, and why that is now the open question</h2>
     * Membership is otherwise decided by full status, in both directions, from one place — see
     * {@code Tessera.admitChunk}. This is the exception: it admits whatever the tick loop hands it,
     * whether or not that ground is loaded. Nothing releases it afterwards either, because a chunk
     * that was never promoted is never demoted. Measured on the corridor scenario: every cycle ends
     * with the released section back in the partition and the two regions merged again, one adoption
     * at a time, while every chunk of that section answers {@code execute if loaded} with no.
     * <p>
     * Whether that is a defect here or a finding about the caller is not yet decided, and the
     * counter alone cannot decide it — {@code adoptions} says it happened, not which of the four
     * call sites did it or what was being ticked. Hence {@code reason}: every caller names itself,
     * the counts are kept apart, and the first adoption from each is logged with the section it
     * created. That is the pair, in the sense of the method note: the count says the path was
     * reached, the breakdown says which path and over what.
     *
     * @param reason short, stable tag for the call site, used for the per-caller breakdown
     * @return the owning region, never {@code null}
     */
    public Region adopt(int chunkX, int chunkZ, String reason) {
        long section = RegionSections.fromChunk(chunkX, chunkZ);
        Region existing = this.sectionToRegion.get(section);
        if (existing != null) {
            return existing;
        }

        this.addChunk(chunkX, chunkZ);
        this.adoptions++;
        this.adoptionsByReason.computeIfAbsent(reason, key -> new java.util.concurrent.atomic.LongAdder()).increment();

        // Once per caller, with the section. A count says ground is being adopted; this says where
        // and by whom, which is the difference between a number to worry about and a lead.
        if (this.reportedAdoptions.add(reason)) {
            LOGGER.info("[Tessera] {} adopted {} from '{}' — ground the partition had not admitted",
                    this.dimension.location(), RegionSections.toString(section), reason);
        }

        return this.sectionToRegion.get(section);
    }

    /** {@return sections brought into the partition over the run} */
    public long sectionsAdded() {
        return this.sectionsAdded;
    }

    /** {@return sections taken out of the partition over the run; see the field for why it is a pair} */
    public long sectionsRemoved() {
        return this.sectionsRemoved;
    }

    public long adoptions() {
        return this.adoptions;
    }

    /** {@return adoptions per call site, highest first, as {@code reason=count}} */
    public String adoptionBreakdown() {
        if (this.adoptionsByReason.isEmpty()) {
            return "none";
        }
        return this.adoptionsByReason.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
                .map(entry -> entry.getKey() + "=" + entry.getValue().sum())
                .collect(java.util.stream.Collectors.joining(" "));
    }

    /**
     * {@return how many chunks the partition currently counts as live}
     * <p>
     * The counter that decides whether a release did anything. A section retires only when its
     * <b>last</b> chunk goes, so "the chunk I released is gone" and "the section is gone" are
     * different facts, and only this one can tell them apart from the outside.
     */
    public int liveChunkCount() {
        return this.liveChunks.size();
    }

    public long merges() {
        return this.merges;
    }

    public long splits() {
        return this.splits;
    }

    /**
     * {@return splits that were skipped because the region still had undelivered mail}
     * <p>
     * Nothing retries them. A deferred split leaves the region disconnected until some later removal
     * re-examines it, so a non-zero value here beside a partition that should have split is the
     * explanation rather than a curiosity.
     */
    public long splitsDeferred() {
        return this.splitsDeferred;
    }

    // -- structural changes --------------------------------------------------------------------

    /**
     * Brings {@code section} into the partition, merging every region near it into one.
     */
    public void addSection(long section) {
        if (this.sectionToRegion.containsKey(section)) {
            return;
        }

        List<Region> neighbours = this.regionsNear(section);

        Region owner;
        if (neighbours.isEmpty()) {
            owner = Region.sectioned(this.dimension);
            this.regions.add(owner);
            this.regionsCreated++;
        } else {
            // Absorb into the largest neighbour: the survivor keeps its section-to-region entries
            // untouched, so the remapping below only has to walk the smaller ones.
            owner = neighbours.get(0);
            for (Region candidate : neighbours) {
                if (candidate.sectionCount() > owner.sectionCount()) {
                    owner = candidate;
                }
            }

            for (Region absorbed : neighbours) {
                if (absorbed == owner) {
                    continue;
                }

                LongIterator it = absorbed.sections().iterator();
                while (it.hasNext()) {
                    this.sectionToRegion.put(it.nextLong(), owner);
                }

                // Region-lifetime state moves before the region stops existing. The survivor owns a
                // superset of what the absorbed region did, so nothing needs re-keying.
                RegionizedState.migrateOnMerge(absorbed, owner);
                owner.absorb(absorbed);
                this.regions.remove(absorbed);
                this.merges++;
            }
        }

        owner.addSection(section);
        this.sectionToRegion.put(section, owner);
        this.sectionsAdded++;

        // After the mapping, never before: a state that seeds this section may ask the partition who
        // owns it, and the honest answer has to be `owner` rather than `nobody yet`.
        RegionizedState.migrateOnAdopt(owner, section);
    }

    /**
     * Removes {@code section} from the partition, splitting its region if that disconnects it.
     */
    public void removeSection(long section) {
        Region owner = this.sectionToRegion.remove(section);
        if (owner == null) {
            return;
        }
        this.sectionsRemoved++;

        // Before anything else: the section is leaving, so state keyed to it must go with it.
        // Merge and split only ever move entries between live regions, so without this a retired
        // section's state would never be reconsidered again.
        RegionizedState.migrateOnRetire(owner, section);

        owner.removeSection(section);

        if (owner.sections().isEmpty()) {
            this.regions.remove(owner);
            if (!owner.inbox().isEmpty()) {
                LOGGER.warn("[Tessera] {} went empty with undelivered mail; messages dropped", owner);
            }
            return;
        }

        // Removing a section can only disconnect the region if that section was a cut point, which
        // needs at least two neighbours that are not otherwise linked. With fewer than two it was a
        // leaf or isolated, and the remainder is provably still connected — skipping the component
        // walk in that case keeps the common chunk-unload path cheap.
        if (this.countNeighbourSectionsIn(owner, section) < 2) {
            return;
        }

        if (!owner.inbox().isEmpty()) {
            this.splitsDeferred++;
            return;
        }

        this.splitIfDisconnected(owner);
    }

    private void splitIfDisconnected(Region owner) {
        List<LongSet> components = connectedComponents(owner.sections());
        if (components.size() <= 1) {
            return;
        }

        // The largest component keeps the existing region, so the fewest section-to-region entries
        // have to be rewritten.
        int largest = 0;
        for (int i = 1; i < components.size(); i++) {
            if (components.get(i).size() > components.get(largest).size()) {
                largest = i;
            }
        }

        for (int i = 0; i < components.size(); i++) {
            if (i == largest) {
                continue;
            }

            LongSet component = components.get(i);
            Region split = Region.sectioned(this.dimension);
            this.regions.add(split);
            this.regionsCreated++;

            LongIterator it = component.iterator();
            while (it.hasNext()) {
                long moved = it.nextLong();
                owner.removeSection(moved);
                split.addSection(moved);
                this.sectionToRegion.put(moved, split);
            }

            this.splits++;
        }

        // Only now, with every section reassigned, can region-lifetime state be redistributed:
        // implementations ask where each of their entries belongs, and the answer has to be the
        // post-split one. Doing this while the mapping was half-updated would scatter state into
        // whichever regions happened to exist at that moment.
        RegionizedState.migrateOnSplit(owner, section -> this.sectionToRegion.get(section));
    }

    // -- helpers -------------------------------------------------------------------------------

    private List<Region> regionsNear(long section) {
        List<Region> found = new ArrayList<>(4);
        int sx = RegionSections.sectionX(section);
        int sz = RegionSections.sectionZ(section);
        int r = RegionSections.MERGE_RADIUS;

        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }

                Region neighbour = this.sectionToRegion.get(RegionSections.asLong(sx + dx, sz + dz));
                if (neighbour != null && !found.contains(neighbour)) {
                    found.add(neighbour);
                }
            }
        }

        return found;
    }

    private int countNeighbourSectionsIn(Region region, long section) {
        int sx = RegionSections.sectionX(section);
        int sz = RegionSections.sectionZ(section);
        int r = RegionSections.MERGE_RADIUS;
        int count = 0;

        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if ((dx != 0 || dz != 0) && region.sections().contains(RegionSections.asLong(sx + dx, sz + dz))) {
                    count++;
                }
            }
        }

        return count;
    }

    private static List<LongSet> connectedComponents(LongSet sections) {
        List<LongSet> components = new ArrayList<>();
        LongSet unvisited = new LongOpenHashSet(sections);
        int r = RegionSections.MERGE_RADIUS;

        while (!unvisited.isEmpty()) {
            long seed = unvisited.iterator().nextLong();
            unvisited.remove(seed);

            LongSet component = new LongOpenHashSet();
            LongArrayList frontier = new LongArrayList();
            component.add(seed);
            frontier.add(seed);

            while (!frontier.isEmpty()) {
                long current = frontier.removeLong(frontier.size() - 1);
                int sx = RegionSections.sectionX(current);
                int sz = RegionSections.sectionZ(current);

                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        long neighbour = RegionSections.asLong(sx + dx, sz + dz);
                        if (unvisited.remove(neighbour)) {
                            component.add(neighbour);
                            frontier.add(neighbour);
                        }
                    }
                }
            }

            components.add(component);
        }

        return components;
    }

    // -- verification --------------------------------------------------------------------------

    /**
     * Checks the invariant directly rather than trusting the code that maintains it.
     * <p>
     * A partition that has silently drifted looks exactly like a correct one until two threads step
     * on each other, at which point the cause is ticks behind the symptom. Verifying the property
     * itself — every section within the merge radius shares an owner, and every region's membership
     * agrees with the lookup map — is the difference between finding a defect here and debugging it
     * later from a corrupted world.
     *
     * @return the number of violations found, zero when the partition is sound
     */
    public int verifyInvariants() {
        int problems = 0;
        int r = RegionSections.MERGE_RADIUS;

        for (Long2ObjectOpenHashMap.Entry<Region> entry : this.sectionToRegion.long2ObjectEntrySet()) {
            long section = entry.getLongKey();
            Region owner = entry.getValue();

            if (!owner.sections().contains(section)) {
                LOGGER.error("[Tessera] Partition defect: {} maps to {} but that region does not list it",
                        RegionSections.toString(section), owner);
                problems++;
            }

            int sx = RegionSections.sectionX(section);
            int sz = RegionSections.sectionZ(section);
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    Region neighbour = this.sectionToRegion.get(RegionSections.asLong(sx + dx, sz + dz));
                    if (neighbour != null && neighbour != owner) {
                        LOGGER.error("[Tessera] Partition defect: {} ({}) neighbours {} ({}) within merge radius",
                                RegionSections.toString(section), owner,
                                RegionSections.toString(RegionSections.asLong(sx + dx, sz + dz)), neighbour);
                        problems++;
                    }
                }
            }
        }

        // Neighbour agreement alone is not enough. A region holding two clusters that are nowhere
        // near each other satisfies it vacuously — every section's neighbours are still its own —
        // yet that region is two independent areas sharing one owner, which is a split that never
        // happened. Connectivity is the property that catches it.
        for (Region region : this.regions) {
            if (region.sections().isEmpty()) {
                LOGGER.error("[Tessera] Partition defect: {} is live but owns nothing", region);
                problems++;
            } else if (connectedComponents(region.sections()).size() > 1) {
                LOGGER.error("[Tessera] Partition defect: {} is disconnected — a split was missed", region);
                problems++;
            }
        }

        return problems;
    }

    public String summary() {
        int largest = 0;
        for (Region region : this.regions) {
            largest = Math.max(largest, region.sectionCount());
        }

        return this.dimension.location() + ": " + this.regions.size() + " region(s), " + this.sectionToRegion.size()
                + " section(s), largest " + largest + " section(s); " + this.merges + " merge(s), " + this.splits
                + " split(s), " + this.splitsDeferred + " split(s) deferred, " + this.regionsCreated + " created, "
                + this.adoptions + " adopted from tick (" + this.adoptionBreakdown() + "); sections " + this.sectionsAdded + " added, "
                + this.sectionsRemoved + " removed, " + this.liveChunks.size() + " live chunk(s)";
    }
}
