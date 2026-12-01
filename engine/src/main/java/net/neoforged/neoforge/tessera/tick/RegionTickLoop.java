/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.tick;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.jetbrains.annotations.Nullable;

/**
 * Turns a level tick into a sequence of region ticks.
 * <p>
 * Until now the tick thread held a claim over an entire level and ticked everything in it in one
 * pass, which made ownership true but uninformative — a claim covering everything is satisfied by
 * everything. Here the work is split by owner: entities and block entities are grouped by the
 * region that owns the ground they stand on, and each group is ticked while holding only that
 * region's claim. From this point an entity reaching into a region that is not its own is a
 * reported violation rather than an invisible one.
 * <p>
 * Still strictly sequential. One thread ticks every region, one after another. The purpose is the
 * structural split and the narrowed claims; running regions concurrently is a separate change, and
 * doing it before this one is correct would only make the failures harder to read.
 *
 * <h2>Two behavioural notes</h2>
 * Ticking order changes: entities are processed region by region rather than in insertion order.
 * That reordering is not incidental, it is what regionisation means — and it is why this stage runs
 * sequentially first, so any behaviour that depended on the old order surfaces on its own rather
 * than tangled with concurrency.
 * <p>
 * Bucketing happens inside a single {@code forEach}, before anything is ticked, so vanilla's
 * iteration guard and its active/passive map swap still do their job. Ticking then runs from the
 * buckets. Entities added mid-tick are not ticked this tick and entities removed mid-tick are
 * skipped by the consumer's own {@code isRemoved} check — the same outcomes vanilla produces.
 */
public final class RegionTickLoop {
    /**
     * Per-level scratch, reused across ticks.
     * <p>
     * Bucketing every entity every tick would otherwise allocate proportionally to entity count at
     * twenty hertz, which is exactly the allocation pattern that makes a parallel engine spend its
     * winnings on garbage collection. The lists are cleared, not discarded.
     */
    private static final Map<ResourceKey<Level>, Buckets> SCRATCH = new HashMap<>();

    private static final LongAdder REGION_TICKS = new LongAdder();
    private static final LongAdder UNOWNED_TICKS = new LongAdder();
    private static final LongAdder POSITIONLESS_TICKER_TICKS = new LongAdder();

    /**
     * Tickers on ground the partition does not own and vanilla is not going to tick.
     * <p>
     * The counter that says {@link #ownerForTicker} declined to extend the partition, rather than
     * that it never had the chance. Read beside {@code adopted from tick}: this one climbing while
     * that one stays flat is the intended state — a ticker list remembering chunks the world has
     * let go, and the partition not following it there.
     */
    private static final LongAdder TICKERS_NOT_TICKING = new LongAdder();

    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();

    /** Distinct ticker classes seen without a position, so each is reported once rather than every tick. */
    private static final java.util.Set<String> POSITIONLESS_REPORTED = new java.util.HashSet<>();

    /**
     * Entity count above which a region is worth telling an operator about, under
     * {@code region-debug-logging}.
     * <p>
     * A region is ticked by exactly one thread, so its entity count is its serial cost: everything
     * in it is work that cannot be spread, however many cores are idle. That makes a large region
     * the shape a lag spike has here, and the number an operator can act on — by breaking up what
     * merged the region, rather than by adding hardware.
     */
    private static final int LARGE_REGION_ENTITIES = 500;

    /** Cooldown per region, so a persistently large region reports periodically rather than every tick. */
    private static final long LARGE_REGION_REPORT_INTERVAL_NANOS = 10_000_000_000L;

    private static final java.util.Map<String, Long> LARGE_REGION_LAST_REPORT = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Reports a region whose serial workload is large enough to show up as a tick spike, broken
     * down by what the entities actually are.
     * <p>
     * The breakdown is the point. A bare total cannot distinguish "the mob cap is broken" from
     * "somebody dropped ten thousand items" from "this is a busy base", and those need opposite
     * responses. The first report of this kind said 5274 entities and started a hunt for a spawning
     * defect in an engine that had not run a single region worker that session; a category split
     * would have answered that in one line. Computed only when the threshold is crossed and the
     * switch is on, so an ordinary tick pays nothing.
     */
    private static void reportIfLarge(Region region, List<Entity> bucket) {
        if (bucket.size() < LARGE_REGION_ENTITIES || !Tessera.regionDebugLogging()) {
            return;
        }

        long now = System.nanoTime();
        Long last = LARGE_REGION_LAST_REPORT.get(region.name());
        if (last != null && now - last < LARGE_REGION_REPORT_INTERVAL_NANOS) {
            return;
        }

        LARGE_REGION_LAST_REPORT.put(region.name(), now);

        int monsters = 0;
        int creatures = 0;
        int items = 0;
        int other = 0;
        for (int i = 0; i < bucket.size(); i++) {
            Entity entity = bucket.get(i);
            if (entity instanceof net.minecraft.world.entity.item.ItemEntity) {
                items++;
            } else {
                switch (entity.getType().getCategory()) {
                    case MONSTER -> monsters++;
                    case CREATURE, WATER_CREATURE, WATER_AMBIENT, AMBIENT, AXOLOTLS -> creatures++;
                    default -> other++;
                }
            }
        }

        LOGGER.warn("[Tessera] Region {} is ticking {} entities on one thread ({} monsters, {} passive, {} items, {} other) — serial work, and it will show as tick time",
                region, bucket.size(), monsters, creatures, items, other);
    }

    private RegionTickLoop() {}

    public static long regionTicks() {
        return REGION_TICKS.sum();
    }

    /**
     * Entities that sat on ground no region owned, ticked under the caller's existing claim.
     * <p>
     * Worth counting rather than ignoring: a persistently high number would mean the partition is
     * not tracking the world the entities actually live in, which would quietly hollow out every
     * ownership guarantee built on top of it.
     * <p>
     * This must now stay at or near zero by construction, because entity attribution goes through
     * {@link ThreadedRegionizer#adopt}, which brings unknown ground into the partition rather than
     * reporting it missing. If it ever climbs, the backstop has a hole.
     */
    public static long unownedTicks() {
        return UNOWNED_TICKS.sum();
    }

    /**
     * Tickers that have no position at all, ticked under the caller's existing claim.
     * <p>
     * Split out from {@link #unownedTicks()} because one number for both was actively misleading:
     * it read as "the partition has drifted from the world" when the truth was "Lithium parks idle
     * block entities behind a placeholder that reports no position". A placeless ticker <i>cannot</i>
     * belong to a region — there is no ground to own — so a large number here is normal and a large
     * number there is a defect. Two situations, opposite meanings, one counter: reported as a single
     * figure it once cost a session's worth of wrong conclusions.
     */
    public static long positionlessTickerTicks() {
        return POSITIONLESS_TICKER_TICKS.sum();
    }

    /** {@return tickers left unowned because vanilla was not going to tick their ground either} */
    public static long tickersNotTicking() {
        return TICKERS_NOT_TICKING.sum();
    }

    /**
     * Opens a bucketing pass for this level's entities.
     * <p>
     * Deliberately shaped so the caller keeps performing {@code entityTickList.forEach(...)} and
     * keeps passing vanilla's own consumer. Mods inject into both — the iteration call and the body
     * that runs per entity — and a redirect that finds no target is a hard load-time crash, not a
     * degraded feature. Restructuring the tick is allowed to change who runs the work and under
     * which claim; it is not allowed to delete the shapes other people's code is attached to.
     */
    public static Buckets entityBuckets(ServerLevel level) {
        Buckets buckets = scratchFor(level.dimension());
        buckets.clear();
        buckets.bind(Tessera.regionizerFor(level.dimension()));
        buckets.bindLevel(level);
        return buckets;
    }

    /**
     * Groups this level's block entity tickers by owner and purges dead ones.
     * <p>
     * The purge is a single level-wide pass: it mutates one shared list and must happen exactly
     * once per tick however the world is partitioned. The returned buckets are then iterated by the
     * caller using vanilla's own loop, for the same injection-target reason as above.
     *
     * @return one bucket per owning region, each to be entered before its tickers run
     */
    public static List<Bucket> blockEntityBuckets(Level level, List<TickingBlockEntity> tickers) {
        Iterator<TickingBlockEntity> purge = tickers.iterator();
        while (purge.hasNext()) {
            if (purge.next().isRemoved()) {
                purge.remove();
            }
        }

        if (!(level instanceof ServerLevel serverLevel)) {
            // The client has no partition and never will: one bucket, no claim, vanilla behaviour.
            return List.of(new Bucket(null, tickers));
        }

        ThreadedRegionizer regionizer = Tessera.regionizerFor(serverLevel.dimension());
        Buckets buckets = scratchFor(serverLevel.dimension());
        buckets.clear();

        for (TickingBlockEntity ticker : tickers) {
            // A ticker may have no position — vanilla's loop tolerates that because it tests
            // isRemoved() before ever asking where the thing is, and a placeholder ticker answers
            // yes. Bucketing has to ask first, so it must tolerate the same data vanilla does:
            // unplaceable tickers go to the unowned bucket, where the vanilla loop handles them
            // exactly as it always has.
            net.minecraft.core.BlockPos pos = ticker.getPos();
            if (pos == null) {
                // Report what these actually are, once. The counter alone conflated two very
                // different situations — a partition that had drifted from the world, and tickers
                // that simply have no place in it — and only one of those is a defect.
                if (POSITIONLESS_REPORTED.add(ticker.getClass().getName())) {
                    LOGGER.info("[Tessera] Ticker without a position: {} (type '{}', removed={})",
                            ticker.getClass().getName(), ticker.getType(), ticker.isRemoved());
                }

                POSITIONLESS_TICKER_TICKS.increment();
                buckets.addTicker(null, ticker);
            } else {
                buckets.addTicker(ownerForTicker(regionizer, serverLevel, ticker, pos), ticker);
            }
        }

        return buckets.tickerBuckets();
    }

    /**
     * {@return the region to bucket a block-entity ticker under, extending the partition only for
     * ground vanilla is actually going to tick}
     *
     * <h2>Why this is not simply {@code adopt}</h2>
     * It was, and the corridor scenario showed what that costs. A released section came straight back
     * into the partition, one adoption at a time, and the breakdown named the caller:
     *
     * <pre>
     * minecraft:overworld adopted [497, 500] from 'ticker:minecraft:chest'
     * </pre>
     *
     * A chest, on a chunk that had stopped being {@code FULL} and answered {@code execute if loaded}
     * with no. Its ticker is still in {@code blockEntityTickers} because vanilla only drops tickers in
     * {@code ChunkMap.processUnloads}, which for that chunk never runs — its holder is kept alive by a
     * neighbouring ticket. Vanilla copes because the loop tests {@code shouldTickBlocksAt} before
     * ticking anything, so the chest is skipped. <b>Bucketing did not test it, and adopted for work
     * that was never going to happen.</b> Since {@code adopt} is the one membership path that does not
     * go through full status, nothing could release that section again — so the partition kept a
     * region merged across ground that was not there.
     *
     * <h2>Why the check is ordered this way</h2>
     * The partition is asked first, so ground it already owns costs one lookup and nothing changes for
     * the overwhelming majority of tickers. Only on a miss does vanilla's predicate get a say, and only
     * if it says yes is the partition extended — which keeps the backstop that §4b exists for, because
     * ground that is genuinely being ticked and unclaimed still gets adopted.
     * <p>
     * {@code shouldTickBlocksAt} is deliberately the same method the loop itself calls a few lines
     * later. Asking a different question here — "is the chunk loaded", say — would be a second
     * predicate for one question, and this project has paid for that three times.
     */
    @Nullable
    private static Region ownerForTicker(
            ThreadedRegionizer regionizer, ServerLevel level, TickingBlockEntity ticker, net.minecraft.core.BlockPos pos) {
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;

        Region owner = regionizer.regionAt(net.neoforged.neoforge.tessera.region.RegionSections.fromChunk(chunkX, chunkZ));
        if (owner != null) {
            return owner;
        }

        if (!level.shouldTickBlocksAt(net.minecraft.world.level.ChunkPos.asLong(chunkX, chunkZ))) {
            // The loop will skip it. Bucketing it as unowned costs nothing and leaves the partition
            // describing the world rather than the ticker list's memory of it.
            TICKERS_NOT_TICKING.increment();
            return null;
        }

        return regionizer.adopt(chunkX, chunkZ, "ticker:" + ticker.getType());
    }

    /**
     * Groups arbitrary per-chunk work by owning region.
     * <p>
     * The dimension is taken from the claim the caller already holds rather than passed in.
     * {@code LevelTicks} and the chunk source do not know which level they belong to, and threading
     * a reference into them would mean patching constructors that mods may also call. The tick
     * thread necessarily holds that level's claim while their work runs, so the information is
     * already present — it just has to be read instead of plumbed.
     *
     * @param chunkKeyOf maps an item to the packed chunk position it belongs to
     * @return one group per owning region; empty if no claim identifies a level
     */
    public static <T> List<Group<T>> groupByChunk(Collection<T> items, ToLongFunction<T> chunkKeyOf) {
        RegionContext context = TickThread.currentContext();
        ResourceKey<Level> dimension = context == null ? null : context.region().dimension();
        if (dimension == null || items.isEmpty()) {
            return items.isEmpty() ? List.of() : List.of(new Group<>(null, new ArrayList<>(items)));
        }

        ThreadedRegionizer regionizer = Tessera.regionizerFor(dimension);
        Map<Region, List<T>> grouped = new HashMap<>();
        for (T item : items) {
            long chunk = chunkKeyOf.applyAsLong(item);
            Region owner = regionizer.adopt(
                    net.minecraft.world.level.ChunkPos.getX(chunk), net.minecraft.world.level.ChunkPos.getZ(chunk),
                    "groupByChunk");
            grouped.computeIfAbsent(owner, k -> new ArrayList<>()).add(item);
        }

        List<Group<T>> result = new ArrayList<>(grouped.size());
        grouped.forEach((region, bucket) -> result.add(new Group<>(region, bucket)));
        return result;
    }

    /**
     * {@return a claim covering a single position, for work that is one indivisible thing at one
     * place rather than a collection to be grouped}
     */
    public static Group<net.minecraft.core.BlockPos> claimAt(net.minecraft.core.BlockPos pos) {
        List<Group<net.minecraft.core.BlockPos>> groups = groupByChunk(
                List.of(pos), p -> net.minecraft.world.level.ChunkPos.asLong(p.getX() >> 4, p.getZ() >> 4));
        return groups.isEmpty() ? new Group<>(null, List.of(pos)) : groups.get(0);
    }

    /**
     * {@return a group for work that already knows which region owns it}
     * <p>
     * {@link #groupByChunk} exists for collections that have to be sorted by owner first. State that
     * is already stored per region — block events, once each region keeps its own queue — knows the
     * answer before it is asked, and re-deriving it from every position would be doing the
     * partitioning twice.
     */
    public static <T> Group<T> group(@Nullable Region region, List<T> items) {
        return new Group<>(region, items);
    }

    /**
     * A group of per-chunk work and the claim to hold while running it.
     */
    public static final class Group<T> {
        @Nullable
        private final Region region;

        private final List<T> items;

        /** Stamped by {@link #enter()} and read by {@link #exit()}; zero when profiling is off. */
        private long phase;

        Group(@Nullable Region region, List<T> items) {
            this.region = region;
            this.items = items;
        }

        public List<T> items() {
            return this.items;
        }

        public void enter() {
            if (this.region == null) {
                UNOWNED_TICKS.add(this.items.size());
                return;
            }

            REGION_TICKS.increment();
            TickThread.enterRegion(this.region);
            Tessera.recordInboxDrain(this.region);
            this.phase = RegionTickProfiler.begin();
        }

        public void exit() {
            if (this.region != null) {
                RegionTickProfiler.end(RegionTickProfiler.Phase.CHUNK_WORK, this.phase);
                TickThread.exitRegion();
            }
        }
    }

    /**
     * One region's share of a tick, and the claim that has to be held while it runs.
     */
    public static final class Bucket {
        @Nullable
        private final Region region;

        private final List<TickingBlockEntity> tickers;

        /** Stamped by {@link #enter()} and read by {@link #exit()}; zero when profiling is off. */
        private long phase;

        Bucket(@Nullable Region region, List<TickingBlockEntity> tickers) {
            this.region = region;
            this.tickers = tickers;
        }

        public List<TickingBlockEntity> tickers() {
            return this.tickers;
        }

        public void enter() {
            if (this.region == null) {
                // The ownerless bucket. Deliberately counts nothing: it now holds two unrelated
                // populations — tickers with no position at all, and tickers whose ground vanilla is
                // not going to tick — and one counter fed by both is exactly the conflation that
                // positionlessTickerTicks() was split out of unownedTicks() to end. Each is counted
                // where it is recognised instead.
                return;
            }

            REGION_TICKS.increment();
            TickThread.enterRegion(this.region);
            Tessera.recordInboxDrain(this.region);
            this.phase = RegionTickProfiler.begin();
        }

        public void exit() {
            if (this.region != null) {
                RegionTickProfiler.end(RegionTickProfiler.Phase.BLOCK_ENTITIES, this.phase);
                TickThread.exitRegion();
            }
        }
    }

    private static Region ownerOf(ThreadedRegionizer regionizer, Entity entity) {
        net.minecraft.core.BlockPos pos = entity.blockPosition();
        return regionizer.adopt(pos.getX() >> 4, pos.getZ() >> 4, "entity:" + entity.getType().toShortString());
    }

    private static Buckets scratchFor(ResourceKey<Level> dimension) {
        return SCRATCH.computeIfAbsent(dimension, k -> new Buckets());
    }

    /**
     * Groups this tick's work by owning region and replays it, one claim at a time.
     */
    public static final class Buckets {
        private final Map<Region, List<Entity>> entities = new HashMap<>();
        private final Map<Region, List<TickingBlockEntity>> tickers = new HashMap<>();
        private final List<Entity> unownedEntities = new ArrayList<>();
        private final List<TickingBlockEntity> unownedTickers = new ArrayList<>();

        @Nullable
        private ThreadedRegionizer regionizer;

        @Nullable
        private ServerLevel level;

        private int countNonEmpty() {
            int count = 0;
            for (List<Entity> bucket : this.entities.values()) {
                if (!bucket.isEmpty()) {
                    count++;
                }
            }

            return count;
        }

        /**
         * Hands each region's entities to a worker and waits for all of them.
         * <p>
         * Each worker takes the claim for the region it was given and releases it before returning,
         * so no claim outlives the barrier. Entities on ground no region owns are not dispatched:
         * they are ticked afterwards by the caller, under the broader claim it already holds, which
         * is the only claim that legitimately covers them.
         */
        private void runParallel(Consumer<Entity> consumer) {
            List<java.util.concurrent.Callable<Void>> tasks = new ArrayList<>(this.entities.size());
            for (Map.Entry<Region, List<Entity>> entry : this.entities.entrySet()) {
                List<Entity> bucket = entry.getValue();
                if (bucket.isEmpty()) {
                    continue;
                }

                Region region = entry.getKey();
                reportIfLarge(region, bucket);
                tasks.add(() -> {
                    long phase = RegionTickProfiler.begin();
                    REGION_TICKS.increment();
                    TickThread.enterRegion(region);
                    // Neo: server engine - the region's mail, drained immediately after its claim is
                    // taken and before it does any of its own work, exactly as the level-wide region
                    // does in Tessera.enterLevelRegion. Without this a sectioned region's inbox
                    // is write-only: measured as 1 023 655 posted messages and 0 delivered, and it
                    // also blocked every region split, because the regionizer refuses to split a
                    // region whose inbox has not drained.
                    Tessera.recordInboxDrain(region);
                    try {
                        for (int i = 0; i < bucket.size(); i++) {
                            consumer.accept(bucket.get(i));
                        }
                    } finally {
                        TickThread.exitRegion();
                        RegionTickProfiler.end(RegionTickProfiler.Phase.ENTITIES, phase);
                    }

                    return null;
                });
            }

            ServerLevel bound = this.level;
            // Wall time, and the only wall time here: what the server thread gave up waiting. Read
            // against the summed ENTITIES above, which is CPU time across workers - the ratio is
            // how many of them were actually busy.
            long barrier = RegionTickProfiler.begin();
            RegionTickScheduler.runAndAwait(tasks, bound == null ? () -> false : bound.getChunkSource()::pollTask);
            RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER, barrier);
        }

        void clear() {
            this.entities.values().forEach(List::clear);
            this.tickers.values().forEach(List::clear);
            this.unownedEntities.clear();
            this.unownedTickers.clear();
        }

        /**
         * Remembers the level so the barrier can service its chunk queue. Kept here rather than
         * threaded through {@code run()} because that call site lives in a patched vanilla method,
         * and a signature nobody needs to change is a signature that costs nothing on a rebase.
         */
        void bindLevel(ServerLevel level) {
            this.level = level;
        }

        void bind(ThreadedRegionizer regionizer) {
            this.regionizer = regionizer;
        }

        /**
         * Files one entity under its owner. Used as the consumer of vanilla's own
         * {@code entityTickList.forEach}, so the iteration and its guarantees stay untouched.
         */
        public void add(Entity entity) {
            this.add(this.regionizer == null ? null : ownerOf(this.regionizer, entity), entity);
        }

        void add(@Nullable Region region, Entity entity) {
            if (region == null) {
                this.unownedEntities.add(entity);
            } else {
                this.entities.computeIfAbsent(region, k -> new ArrayList<>()).add(entity);
            }
        }

        void addTicker(@Nullable Region region, TickingBlockEntity ticker) {
            if (region == null) {
                this.unownedTickers.add(ticker);
            } else {
                this.tickers.computeIfAbsent(region, k -> new ArrayList<>()).add(ticker);
            }
        }

        List<Bucket> tickerBuckets() {
            List<Bucket> result = new ArrayList<>(this.tickers.size() + 1);
            for (Map.Entry<Region, List<TickingBlockEntity>> entry : this.tickers.entrySet()) {
                if (!entry.getValue().isEmpty()) {
                    result.add(new Bucket(entry.getKey(), entry.getValue()));
                }
            }

            if (!this.unownedTickers.isEmpty()) {
                result.add(new Bucket(null, this.unownedTickers));
            }

            return result;
        }

        public void run(Consumer<Entity> consumer) {
            long dispatch = RegionTickProfiler.begin();
            try {
                this.runBuckets(consumer);
            } finally {
                RegionTickProfiler.end(RegionTickProfiler.Phase.DISPATCH, dispatch);
            }
        }

        private void runBuckets(Consumer<Entity> consumer) {
            if (RegionTickScheduler.isEnabled() && this.countNonEmpty() > 1) {
                this.runParallel(consumer);
            } else {
                for (Map.Entry<Region, List<Entity>> entry : this.entities.entrySet()) {
                    List<Entity> bucket = entry.getValue();
                    if (bucket.isEmpty()) {
                        continue;
                    }

                    long phase = RegionTickProfiler.begin();
                    REGION_TICKS.increment();
                    reportIfLarge(entry.getKey(), bucket);
                    TickThread.enterRegion(entry.getKey());
                    Tessera.recordInboxDrain(entry.getKey()); // Neo: server engine - see runParallel
                    try {
                        for (int i = 0; i < bucket.size(); i++) {
                            consumer.accept(bucket.get(i));
                        }
                    } finally {
                        TickThread.exitRegion();
                        RegionTickProfiler.end(RegionTickProfiler.Phase.ENTITIES, phase);
                    }
                }
            }

            for (int i = 0; i < this.unownedEntities.size(); i++) {
                UNOWNED_TICKS.increment();
                consumer.accept(this.unownedEntities.get(i));
            }
        }
    }
}
