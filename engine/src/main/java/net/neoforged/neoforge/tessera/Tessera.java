/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera;

import com.mojang.logging.LogUtils;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.slf4j.Logger;

/**
 * Entry point for the regionised server engine, and the place ownership is checked.
 * <p>
 * The {@code ensureOwned} methods are the engine's single safety primitive. They are placed at the
 * points where world state is entered, and they answer one question: is the calling thread the
 * owner of the region covering what it is about to touch? Everything else in the engine exists to
 * make the answer "yes" for legitimate access and "no" — loudly, at the offending call site — for
 * everything else.
 * <p>
 * <b>Stage 0</b> has a single region owning every level, held by the server thread for its whole
 * lifetime. Every ownership check therefore reduces to "is the caller the server thread". That is
 * intentionally weak as a safety property and strong as a <i>diagnostic</i>: it produces a
 * complete inventory of the code that reaches world state from somewhere other than the tick
 * thread — foreign mod pools, netty handlers, chunk workers — which is exactly the surface later
 * stages have to account for, and exactly the surface a mixin-based design can never enumerate.
 */
public final class Tessera {
    private static final Logger LOGGER = LogUtils.getLogger();

    /** System property selecting the {@link Policy}, e.g. {@code -Dneoforge.tessera.ownership=STRICT}. */
    public static final String POLICY_PROPERTY = "neoforge.tessera.ownership";

    private static final String ENGINE_PACKAGE = "net.neoforged.neoforge.tessera.";

    /** Call sites that have already been reported, so one hot violation cannot flood the log. */
    private static final Map<String, Boolean> REPORTED_SITES = new ConcurrentHashMap<>();

    /** One level-wide claim per level. Populated on demand; levels are few and long-lived. */
    private static final Map<ResourceKey<Level>, Region> LEVEL_REGIONS = new ConcurrentHashMap<>();

    /** One partition per level, maintained from chunk lifecycle events. */
    private static final Map<ResourceKey<Level>, ThreadedRegionizer> REGIONIZERS = new ConcurrentHashMap<>();

    /** Dimensions whose region has been entered at least once, for the one-shot positive control. */
    private static final Map<ResourceKey<Level>, Boolean> ENTERED_DIMENSIONS = new ConcurrentHashMap<>();

    /** Counts narrowings into a level region, proving the per-level claim is actually taken. */
    private static final LongAdder REGION_ENTRIES = new LongAdder();

    /** Counts inbox messages executed, so cross-region traffic is visible rather than inferred. */
    private static final LongAdder MESSAGES_PROCESSED = new LongAdder();

    /** Counts level-wide task drains turned away because the caller held only part of the level. */
    private static final LongAdder GLOBAL_TASKS_REFUSED = new LongAdder();

    /** Counts appends to a level-wide list deferred because a region thread was making them. */
    private static final LongAdder APPENDS_DEFERRED = new LongAdder();

    private static final LongAdder OWNED_CHUNK_READS = new LongAdder();

    private static final LongAdder FOREIGN_CHUNK_READS = new LongAdder();

    private static final Map<String, Boolean> REPORTED_FOREIGN_READS = new ConcurrentHashMap<>();

    private static final LongAdder OWNED_CHUNK_MISSES = new LongAdder();

    private static final Map<String, Boolean> REPORTED_CHUNK_MISSES = new ConcurrentHashMap<>();

    /** Counts foreign-thread assertions satisfied by a region claim instead of by the server thread. */
    private static final LongAdder CLAIMS_VOUCHED = new LongAdder();

    /** Counts assertions left to fail, because the caller held no claim to vouch for it. */
    private static final LongAdder CLAIMS_REFUSED = new LongAdder();

    /** Counts off-thread chunk shortcuts taken back from a mod so ownership governs the read. */
    private static final LongAdder SHORTCUTS_RECLAIMED = new LongAdder();

    /** Region entries between partition samples; roughly every 20 seconds with three levels. */
    private static final int PARTITION_SAMPLE_INTERVAL = 1200;

    private static final java.util.concurrent.atomic.AtomicLong PARTITION_SAMPLE_TICKER = new java.util.concurrent.atomic.AtomicLong();

    /**
     * Times {@code ChunkMap.processUnloads} announced a chunk as dropped.
     * <p>
     * The one number that separates "the unload hook is never reached" from "it is reached and the
     * partition ignores it". Everything else about the leak has been an inference; this is not.
     */
    private static final LongAdder CHUNK_RELEASES = new LongAdder();

    /**
     * Times a chunk was announced as having reached full status.
     * <p>
     * The other half of {@link #CHUNK_RELEASES}. Membership of the partition is one question and it
     * needs one predicate; counting both announcements is how a mismatch between them becomes
     * visible instead of accumulating as ground the partition owns and the world does not have.
     */
    private static final LongAdder CHUNK_ADMISSIONS = new LongAdder();

    private static final LongAdder VIOLATIONS = new LongAdder();

    /**
     * Counts every check performed, passing or not.
     * <p>
     * Stage 0 instrumentation, and not optional: "no violations" is only a claim about safety if
     * the checks actually ran. Zero violations out of zero checks and zero violations out of
     * millions look identical in a log, and only one of them means anything. This is removed or
     * gated once the ownership model is trusted and the policy moves to {@link Policy#OFF}.
     */
    private static final LongAdder CHECKS = new LongAdder();

    /**
     * Violations of the level-wide-state rule, counted apart from {@link #VIOLATIONS}.
     * <p>
     * These are a different claim about safety and folding them together would destroy both.
     * {@link #VIOLATIONS} answers "did a thread write ground it does not own", measured against
     * {@link #CHECKS} at block granularity; this answers "did a thread mutate a structure that
     * belongs to the whole level". A single number covering both would let a million POI reports
     * bury one block violation, and would make the published figure — one violation in 36 620 678
     * checks — mean something different from what it meant when it was published.
     * <p>
     * The reporting path stays shared: one place that logs, dedupes by call site and honours
     * {@link Policy#STRICT}. Only the arithmetic is separate.
     */
    private static final LongAdder LEVEL_WIDE_VIOLATIONS = new LongAdder();

    /**
     * Level-wide-state checks performed, passing or not. The witness for {@link
     * #LEVEL_WIDE_VIOLATIONS}, and the reason this pair exists at all: {@code PoiManager} was
     * corrupted for the whole life of this project while the ownership counters read clean, because
     * nothing had ever asked this question anywhere.
     */
    private static final LongAdder LEVEL_WIDE_CHECKS = new LongAdder();

    /**
     * Of the level-wide accesses that violated, how many named ground the caller already owned.
     * <p>
     * This pair is not instrumentation for its own sake — it is the measurement that decides what
     * the POI state <i>is</i>, which §9 rule 1 says has to be settled before a mechanism is chosen.
     * The structures are level-wide containers holding position-keyed contents, and the two possible
     * answers need opposite repairs:
     * <ul>
     * <li>every violating access falls inside the caller's own claim — then only the <i>container</i>
     * is shared, and it partitions like the tracker index with no cross-region traffic at all;</li>
     * <li>some fall outside — then partitioning alone loses those accesses, and they have to be
     * posted to the owning region like the inbox, one tick late.</li>
     * </ul>
     * The merge radius predicts the first: POI propagation reaches six vanilla sections, 96 blocks,
     * and a region owns every section within 128 blocks of the ones it holds. A prediction is not a
     * measurement, which is what this counts.
     */
    private static final LongAdder LEVEL_WIDE_IN_CLAIM = new LongAdder();

    /** The other half of {@link #LEVEL_WIDE_IN_CLAIM}: ground the caller did not own either. */
    private static final LongAdder LEVEL_WIDE_OUTSIDE_CLAIM = new LongAdder();

    /**
     * Accesses per structure, so "no violations" can be told from "never reached".
     * <p>
     * The totals alone cannot do that once more than one structure is checked. A run that reports
     * five million clean accesses looks identical whether all five million came from POI storage and
     * {@code StructureCheck} was never entered, or whether both were exercised — and those two runs
     * justify completely different confidence. Six structures share one counter; six names do not.
     * <p>
     * Keyed by the constant description each call site passes, so the map has as many entries as
     * there are call sites and never grows at runtime.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, LongAdder> LEVEL_WIDE_BY_STRUCTURE = new java.util.concurrent.ConcurrentHashMap<>();

    private static void recordStructure(String structure) {
        LEVEL_WIDE_BY_STRUCTURE.computeIfAbsent(structure, key -> new LongAdder()).increment();
    }

    /** {@return level-wide accesses per structure, for the panel and the shutdown summary} */
    public static java.util.Map<String, Long> levelWideByStructure() {
        java.util.Map<String, Long> snapshot = new java.util.TreeMap<>();
        LEVEL_WIDE_BY_STRUCTURE.forEach((name, count) -> snapshot.put(name, count.sum()));
        return snapshot;
    }

    private static volatile Policy policy = readPolicyProperty();

    /**
     * Operator switches read from {@code server.properties}, not from a system property.
     * <p>
     * The ownership policy stays a {@code -D} flag because it changes what the engine <i>does</i>
     * and belongs with the launch configuration. These two only change what an operator is told,
     * so they belong where an operator already looks. Both default to off: an engine that is
     * noisier or slower out of the box than the server it replaces is a worse server.
     */
    private static volatile boolean regionDebugLogging;

    private static volatile boolean simpleConsole;

    private Tessera() {}

    /**
     * Applies the dedicated server's properties. Called once, from server startup.
     */
    public static void applyServerProperties(boolean debugRegions, boolean quietConsole) {
        regionDebugLogging = debugRegions;
        simpleConsole = quietConsole;
        LOGGER.info("[Tessera] region-debug-logging={}, simple-console={}", debugRegions, quietConsole);
    }

    /**
     * {@return whether to report regions large enough to be worth an operator's attention}
     */
    public static boolean regionDebugLogging() {
        return regionDebugLogging;
    }

    /** Last spawn-cap report per dimension, so this says something once in a while, not every tick. */
    private static final Map<ResourceKey<Level>, Long> SPAWN_CAP_LAST_REPORT = new ConcurrentHashMap<>();

    private static final long SPAWN_CAP_REPORT_INTERVAL_NANOS = 30_000_000_000L;

    /**
     * Reports the number the vanilla mob cap is computed from.
     *
     * <h2>Why this is worth a line in the log</h2>
     * The cap is not a constant. Vanilla computes it as
     * {@code category.getMaxInstancesPerChunk() * naturalSpawnChunkCount / 289}, where 289 is the
     * 17×17 chunks around one player that the number was calibrated against. It therefore scales
     * linearly with how much ground is entity-ticking — and a chunk system that keeps several
     * thousand chunks live raises the cap by the same factor, with nothing anywhere looking broken.
     * <p>
     * This engine does not touch spawning: no patch of ours is near {@code NaturalSpawner}, and a
     * scan of all 212 installed mods found none touching either the cap formula or this input. So
     * when a region reports three thousand monsters, the question is not "who broke the cap" but
     * "what is this number", and until now nothing could answer it. A count near 289 means the cap
     * is vanilla's ~70 and something is spawning outside it; a count in the thousands means the cap
     * is doing exactly what it was told and the ground being ticked is the thing to reduce.
     */
    public static void reportSpawnCapInput(Level level, int naturalSpawnChunkCount) {
        if (!regionDebugLogging || !(level instanceof ServerLevel serverLevel)) {
            return;
        }

        long now = System.nanoTime();
        Long last = SPAWN_CAP_LAST_REPORT.get(serverLevel.dimension());
        if (last != null && now - last < SPAWN_CAP_REPORT_INTERVAL_NANOS) {
            return;
        }

        SPAWN_CAP_LAST_REPORT.put(serverLevel.dimension(), now);
        LOGGER.info("[Tessera] {}: {} chunk(s) eligible for spawning — vanilla monster cap is {} (70 x {} / 289; vanilla's reference is 289)",
                serverLevel.dimension().location(), naturalSpawnChunkCount,
                70 * naturalSpawnChunkCount / 289, naturalSpawnChunkCount);
    }

    /**
     * {@return whether to suppress the engine's routine progress chatter}
     * <p>
     * Suppresses the periodic partition samples and similar recurring lines. Deliberately does not
     * suppress warnings, violations or the shutdown summary — a quiet mode that can hide a defect
     * is not a readability feature, it is a way to lose one.
     */
    public static boolean simpleConsole() {
        return simpleConsole;
    }

    /**
     * How an ownership violation is handled.
     */
    public enum Policy {
        /** Checks are skipped entirely. Intended for production once a configuration is trusted. */
        OFF,
        /**
         * Violations are logged once per call site, with the stack that produced them, and
         * execution continues. This is the default because it inventories <i>every</i> violating
         * path in a single run — throwing on the first one reveals exactly one per boot.
         */
        LOG,
        /**
         * Violations throw {@link OwnershipViolationException}. This is the mode that makes the
         * engine's guarantee real, and the mode development should run in once the inventory
         * gathered under {@link #LOG} is empty.
         */
        STRICT
    }

    public static Policy policy() {
        return policy;
    }

    public static void setPolicy(Policy newPolicy) {
        policy = java.util.Objects.requireNonNull(newPolicy, "policy");
        LOGGER.info("[Tessera] Ownership policy set to {}", newPolicy);
    }

    /**
     * {@return whether the calling thread currently owns a region}
     */
    public static boolean isOwned() {
        return TickThread.currentContext() != null;
    }

    /**
     * {@return whether level-wide deferred work may run right now}
     * <p>
     * The chunk system queues tasks that mutate blocks anywhere in the level — arrival portals,
     * post-generation fixups, light updates — and something has to drain that queue. Vanilla drains
     * it between phases, where a level-wide claim is legitimately held. Mods drain it more eagerly:
     * a measured run caught C2ME calling into it from inside an entity tick, at which point the
     * thread holds one sixteen-section region and the task it runs writes a block four thousand
     * blocks away. Under a level-wide claim that was invisible. Under a narrowed one it is a
     * reported violation, and under real parallelism it would be a data race.
     * <p>
     * Refusing to run the queue while a narrowed claim is held closes it for every caller at once,
     * rather than chasing each mod that drains early. Nothing is lost: the tasks run in the very
     * same tick, a few phases later, where the broader claim makes them legal.
     */
    /**
     * {@return whether the calling thread owns the region covering the given chunk}
     * <p>
     * The question vanilla's chunk source asks instead is "are you the server thread", which in a
     * regionised engine is the wrong question and a deadlocking one: a worker that owns the ground
     * it is standing on gets sent to a thread parked at the tick barrier waiting for it. Ownership
     * is the property that actually makes the read safe, so ownership is what gets asked.
     */
    public static boolean ownsChunk(Level level, int chunkX, int chunkZ) {
        RegionContext context = TickThread.currentContext();
        if (context == null) {
            return false;
        }

        if (claimsChunk(level, chunkX, chunkZ)) {
            OWNED_CHUNK_READS.increment();
            return true;
        }

        // A read reaching outside the caller's region. Sequentially this was invisible — the engine
        // instruments writes, and a read simply returned the right answer. In parallel it is the
        // first thing that breaks, because the fallback hands the request to a thread parked at the
        // tick barrier. Recording where these come from is what turns "it hangs" into a list of
        // call sites to fix.
        FOREIGN_CHUNK_READS.increment();
        if (policy != Policy.OFF) {
            String site = callSite();
            if (REPORTED_FOREIGN_READS.size() < 40 && REPORTED_FOREIGN_READS.putIfAbsent(site, Boolean.TRUE) == null) {
                LOGGER.warn("[Tessera] Cross-region chunk read at {} — chunk [{}, {}] is not owned by {}",
                        site, chunkX, chunkZ, context.region());
            }
        }

        return false;
    }

    // ---------------------------------------------------------------------------------------
    // The compatibility surface for foreign thread assertions.
    //
    // Other mods police world access the only way a mod can: by comparing the current thread to
    // the server thread. That test was exactly right for the engine they were written against and
    // is exactly wrong for this one — a region worker is a legal writer, and no mod has any way to
    // know it. The answer is not to delete their assertion, which would leave genuinely unsafe
    // threads unpoliced, but to widen it by precisely one case: a thread carrying a claim that
    // covers what it is touching. Everything else still fails, and still fails at their call site
    // with their message.
    //
    // These are called from compat shims that live outside the fork, so they are public API and
    // every one of them counts. A shim that silently stops matching after a mod update is the
    // failure this project has already paid for twice; a counter that reads zero where the run
    // completed is what makes that visible instead of invisible.
    // ---------------------------------------------------------------------------------------

    /**
     * {@return whether the calling thread's region claim vouches for an assertion that would
     * otherwise demand the server thread}
     * <p>
     * Used where the guarded state is <i>not</i> position-keyed and a chunk cannot be named:
     * {@code ChunkMap}'s entity tracking is the current case. Asking for a covering claim there
     * would be asking the wrong question — that map is keyed by entity id, it is level-wide by
     * construction, and Slice 14.5 made it lock-free precisely because ownership cannot partition
     * it. What makes the mutation safe is therefore not <i>which</i> ground the caller owns but
     * that it is a tick thread operating under a claim at all, rather than a netty handler or a
     * foreign pool that never entered the tick model.
     */
    public static boolean vouchesForAsyncAccess() {
        if (TickThread.currentContext() == null) {
            CLAIMS_REFUSED.increment();
            return false;
        }

        CLAIMS_VOUCHED.increment();
        return true;
    }

    /**
     * {@return whether the calling thread holds a claim covering the given chunk}
     * <p>
     * The predicate behind {@link #ownsChunk}, without its accounting. Kept separate so a compat
     * shim can ask the ownership question without inflating the owned-read count that the shim
     * exists to make measurable in the first place.
     */
    public static boolean claimsChunk(Level level, int chunkX, int chunkZ) {
        return claimsChunk(level.dimension(), chunkX, chunkZ);
    }

    /**
     * The dimension-keyed form of {@link #claimsChunk(Level, int, int)}, for callers that hold a
     * dimension rather than a level — and for tests, which can build a claim without building a
     * world.
     */
    public static boolean claimsChunk(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
        RegionContext context = TickThread.currentContext();
        return context != null && context.region().covers(dimension, RegionSections.fromChunk(chunkX, chunkZ));
    }

    /**
     * {@return whether a mod's off-thread chunk shortcut should stand aside for the engine's own}
     * <p>
     * Chunk sources get rewritten. A mod that answers off-thread chunk reads from the visible chunk
     * map is doing what this engine does and doing it correctly — but it decides on
     * {@code Thread.currentThread() != mainThread}, which every region worker satisfies, so it
     * answers first and the engine's fast path never executes. Nothing breaks; the reads simply
     * stop being attributable, and a run reports zero owned reads where the clean room reports a
     * billion. That is not a quiet success, it is the instrument being switched off.
     * <p>
     * Standing aside only for chunks the caller <i>owns</i> keeps the split honest: those reads go
     * back through ownership and get counted, and every other off-thread read is still the other
     * mod's business, unchanged.
     */
    public static boolean reclaimsChunkShortcut(Level level, int chunkX, int chunkZ) {
        if (!claimsChunk(level, chunkX, chunkZ)) {
            return false;
        }

        SHORTCUTS_RECLAIMED.increment();
        return true;
    }

    public static long claimsVouched() {
        return CLAIMS_VOUCHED.sum();
    }

    public static long shortcutsReclaimed() {
        return SHORTCUTS_RECLAIMED.sum();
    }

    /**
     * Records that a read of an owned chunk could not be served without loading it.
     * <p>
     * This is the case that still blocks. The caller owns the ground, so ownership is not the
     * problem — the chunk simply is not resident, and making it resident is a chunk-system
     * operation that belongs to the server thread. Which is parked at the tick barrier. Counting it
     * separately from a cross-region read matters because the two need opposite fixes: one is code
     * reaching where it should not, the other is the chunk system not being regionised.
     */
    public static void recordOwnedChunkMiss(int chunkX, int chunkZ) {
        OWNED_CHUNK_MISSES.increment();
        if (policy == Policy.OFF) {
            return;
        }

        String site = callSite();
        if (REPORTED_CHUNK_MISSES.size() < 40 && REPORTED_CHUNK_MISSES.putIfAbsent(site, Boolean.TRUE) == null) {
            LOGGER.warn("[Tessera] Owned chunk [{}, {}] not resident; falling back to the blocking load at {}",
                    chunkX, chunkZ, site);
        }
    }

    public static long ownedChunkReads() {
        return OWNED_CHUNK_READS.sum();
    }

    public static long ownedChunkMisses() {
        return OWNED_CHUNK_MISSES.sum();
    }

    public static long foreignChunkReads() {
        return FOREIGN_CHUNK_READS.sum();
    }

    public static java.util.Set<String> foreignChunkReadSites() {
        return REPORTED_FOREIGN_READS.keySet();
    }

    /**
     * Depth of a blocking wait for chunk-system work on the calling thread.
     *
     * <h2>The deadlock this exists to prevent</h2>
     * {@link #mayRunGlobalTasks()} refuses the chunk executor's queue while a narrowed claim is
     * held, which is right for the case it was written for: a caller draining the queue
     * <i>opportunistically</i> from inside a region tick, running level-wide block mutations under a
     * claim that does not cover them. The work simply happens a few phases later.
     * <p>
     * It is catastrophically wrong for the other kind of caller. {@code managedBlock} does not drain
     * the queue to be helpful, it drains it because it <i>cannot proceed</i> until a specific future
     * completes — and that future completes by running a task in that same queue. Refusing there
     * makes the thread wait forever for work it is itself refusing to do:
     *
     * <pre>
     * tickBlockEntities → VaultBlockEntity.setChanged → updateNeighbourForOutputSignal
     *   → getBlockState → getChunk → managedBlock → pollTask → refused → park → watchdog at 60s
     * </pre>
     *
     * Measured with zero mods on a fresh world, one minute after a player joined. It never appeared
     * in the modpack because C2ME loads chunks on its own threads, so the future completed without
     * the main thread's queue being involved at all — the engine was, without anyone noticing,
     * depending on a third-party chunk system to avoid deadlocking.
     * <p>
     * So the distinction is not "who is asking" but "is the asker blocked on the answer". A blocking
     * wait runs the queue; an opportunistic drain still does not.
     */
    private static final ThreadLocal<int[]> CHUNK_WAIT_DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    /**
     * When this thread's outermost chunk wait began, so the time can be attributed to waiting rather
     * than to whatever phase the thread was in when it blocked.
     * <p>
     * Only the outermost is timed. The scope nests, and timing every level would count the same
     * blocked microsecond once per level of nesting — a counter that grows with call depth rather
     * than with the thing it claims to measure.
     */
    private static final ThreadLocal<long[]> CHUNK_WAIT_STARTED = ThreadLocal.withInitial(() -> new long[1]);

    private static final LongAdder GLOBAL_TASKS_PERMITTED_WHILE_BLOCKED = new LongAdder();

    /**
     * Marks the calling thread as blocked until chunk-system work completes. Always pair with
     * {@link #exitChunkWait()} in a {@code finally}.
     */
    public static void enterChunkWait() {
        if (CHUNK_WAIT_DEPTH.get()[0]++ == 0) {
            CHUNK_WAIT_STARTED.get()[0] = net.neoforged.neoforge.tessera.tick.RegionTickProfiler.begin();
        }
    }

    public static void exitChunkWait() {
        int[] depth = CHUNK_WAIT_DEPTH.get();
        if (depth[0] > 0 && --depth[0] == 0) {
            long[] startedAt = CHUNK_WAIT_STARTED.get();
            net.neoforged.neoforge.tessera.tick.RegionTickProfiler.end(
                    net.neoforged.neoforge.tessera.tick.RegionTickProfiler.Phase.CHUNK_WAIT, startedAt[0]);
            startedAt[0] = 0L;
        }
    }

    public static long globalTasksPermittedWhileBlocked() {
        return GLOBAL_TASKS_PERMITTED_WHILE_BLOCKED.sum();
    }

    public static boolean mayRunGlobalTasks() {
        RegionContext context = TickThread.currentContext();
        if (context == null || context.region().isLevelWide()) {
            return true;
        }

        // Blocked on the answer: run the queue, or hang on it. Counted rather than silent, because
        // this is a claim being exceeded — the tasks really can mutate ground this thread does not
        // own — and a bounded exception that nobody can see is indistinguishable from a bug.
        if (CHUNK_WAIT_DEPTH.get()[0] > 0) {
            GLOBAL_TASKS_PERMITTED_WHILE_BLOCKED.increment();
            return true;
        }

        // Counted, because the alternative is claiming a fix on the strength of a symptom that no
        // longer appears. The violation this guard exists for surfaced exactly once and is not
        // reliably reproducible here, so its absence proves nothing on its own. A non-zero count
        // does: it is the guard turning away a drain that would otherwise have run under a narrowed
        // claim, which is the situation that would be a data race once regions run in parallel.
        GLOBAL_TASKS_REFUSED.increment();
        return false;
    }

    public static long globalTasksRefused() {
        return GLOBAL_TASKS_REFUSED.sum();
    }

    /**
     * {@return whether the calling thread is inside a region rather than covering a whole level}
     * <p>
     * The question every piece of level-wide bookkeeping has to ask before it mutates itself. A
     * thread holding a sectioned claim is, by construction, one of several running at this instant,
     * so it may append to nothing that another of them can also append to. A thread holding a
     * level-wide claim — or none at all, which is the chunk loader and the client — is alone, and
     * keeps vanilla's behaviour untouched.
     * <p>
     * Deliberately the inverse of {@link #mayRunGlobalTasks()} rather than a call to it: that one
     * counts its refusals, because it exists to prove a specific guard fires. This one is asked on
     * ordinary paths where a counter would measure nothing but how busy the server is.
     */
    public static boolean holdsNarrowedClaim() {
        RegionContext context = TickThread.currentContext();
        return context != null && !context.region().isLevelWide();
    }

    /**
     * {@return whether an append to a level-wide list has to be deferred to the pending queue}
     * <p>
     * The counting variant of {@link #holdsNarrowedClaim()}, for the two call sites where the answer
     * decides whether a shared {@code ArrayList} is written from a region thread. The count is the
     * evidence: vanilla defers only while block entities are ticking, which leaves the whole entity
     * phase appending straight into the shared list from every worker at once, and a clean run
     * proves nothing about a race that simply did not happen to interleave. A non-zero number here
     * is the guard being exercised — the appends that would have been the race.
     */
    public static boolean appendMustDefer() {
        if (!holdsNarrowedClaim()) {
            return false;
        }

        APPENDS_DEFERRED.increment();
        return true;
    }

    public static long appendsDeferred() {
        return APPENDS_DEFERRED.sum();
    }

    /**
     * Asserts that work which cannot belong to any single region is not running inside one.
     * <p>
     * Some phases are genuinely level-wide and regionalising them would be wrong rather than merely
     * hard. Entity section bookkeeping is the clearest case: it maintains one index of where every
     * entity in the level lives, and splitting that index is not a scheduling change but a redesign
     * of how entities are stored. Such phases belong to a global tick that, once regions run in
     * parallel, must be exclusive of them.
     * <p>
     * Stating it as a check rather than a comment means the intent is verified on every run instead
     * of trusted. If a future change ever runs one of these phases inside a region claim, it is
     * reported at that moment rather than discovered as corruption later.
     */
    public static void requireLevelWideClaim(String phase) {
        LEVEL_WIDE_CHECKS.increment();
        recordStructure(phase);

        RegionContext context = TickThread.currentContext();
        if (context == null || context.region().isLevelWide()) {
            return;
        }

        violation("level-wide phase '" + phase + "' from inside a region", LEVEL_WIDE_VIOLATIONS);
    }

    /**
     * Asserts that a level-wide container is being touched at a section the caller owns.
     *
     * <h2>What changed, and why this is no longer a violation</h2>
     * The first version of this check reported every worker access to POI state, because at that
     * point nobody knew whether those accesses were disjoint. They are. Measured on 451 mods with
     * two villages 3 200 blocks apart: <b>5 545 454 accesses, all naming ground the calling worker
     * owned, none outside it</b> — which is what the merge radius predicts, POI distance reaching
     * six vanilla sections against a partition section of eight chunks.
     * <p>
     * So the container is now concurrent ({@link
     * net.neoforged.neoforge.tessera.state.ConcurrentLong2ObjectMap}) and the safety argument is
     * two-part: the map tolerates concurrent access, and the <i>entries</i> never collide because
     * each worker only ever touches its own sections. This check is the second half of that
     * argument. An access inside the claim is a bounded exception being exercised and is counted;
     * an access outside it means the disjointness premise has failed, and that is reported loudly —
     * because at that moment a concurrent map is no longer enough.
     *
     * @param structure a constant description of the container being touched
     * @param section   a <i>vanilla</i> {@code SectionPos} key, sixteen blocks on a side
     */
    public static void requireOwnSection(String structure, long section) {
        LEVEL_WIDE_CHECKS.increment();
        recordStructure(structure);

        RegionContext context = TickThread.currentContext();
        if (context == null || context.region().isLevelWide()) {
            return;
        }

        if (classifyAgainstClaim(context.region(), section)) {
            return;
        }

        violation("level-wide structure '" + structure + "' at " + net.minecraft.core.SectionPos.of(section)
                + " outside the claim held", LEVEL_WIDE_VIOLATIONS);
    }

    /**
     * Records whether the vanilla section {@code section} lies inside {@code region}'s claim.
     * <p>
     * The parameter is a <i>vanilla</i> {@code SectionPos} key — sixteen blocks on a side — and the
     * partition's sections are {@value net.neoforged.neoforge.tessera.region.RegionSections#SHIFT}
     * chunks on a side, so the y component is dropped and the horizontal coordinates are rekeyed.
     * Two packings for the word "section" is a trap worth naming: reading one as the other produces
     * a plausible number that is wrong everywhere except at the origin.
     */
    private static boolean classifyAgainstClaim(Region region, long section) {
        long partitionSection = RegionSections.fromChunk(
                net.minecraft.core.SectionPos.x(section), net.minecraft.core.SectionPos.z(section));

        if (region.covers(region.dimension(), partitionSection)) {
            LEVEL_WIDE_IN_CLAIM.increment();
            return true;
        }

        LEVEL_WIDE_OUTSIDE_CLAIM.increment();
        return false;
    }

    /**
     * {@link #requireOwnSection(String, long)} for containers keyed by chunk rather than by vanilla
     * section.
     * <p>
     * {@code StructureCheck} keys on {@code ChunkPos.toLong()} and {@code LevelTicks} on the same,
     * while POI keys on {@code SectionPos.asLong()}. Three packings share the word "position" in this
     * codebase and decoding one as another produces a number that is plausible, wrong away from the
     * origin, and reports "everything is in claim" — so the decode lives here, once per packing,
     * rather than at each call site.
     */
    public static void requireOwnChunk(String structure, long chunkPos) {
        LEVEL_WIDE_CHECKS.increment();
        recordStructure(structure);

        RegionContext context = TickThread.currentContext();
        if (context == null || context.region().isLevelWide()) {
            return;
        }

        Region region = context.region();
        long partitionSection = RegionSections.fromChunk(
                net.minecraft.world.level.ChunkPos.getX(chunkPos), net.minecraft.world.level.ChunkPos.getZ(chunkPos));

        if (region.covers(region.dimension(), partitionSection)) {
            LEVEL_WIDE_IN_CLAIM.increment();
            return;
        }

        LEVEL_WIDE_OUTSIDE_CLAIM.increment();
        violation("level-wide structure '" + structure + "' at chunk "
                + new net.minecraft.world.level.ChunkPos(chunkPos) + " outside the claim held", LEVEL_WIDE_VIOLATIONS);
    }

    /**
     * {@link #requireOwnSection(String, long)} for entries identified by a block position.
     * <p>
     * {@code Raids} is the case this exists for, and it differs from the others in a way worth
     * stating: its container is keyed by raid id, not by position, so the <i>map</i> cannot be
     * partitioned. Each raid, however, has a centre, and a raid whose centre is in the caller's own
     * claim is an entry no other worker is touching. Making the container concurrent removes the
     * collision on the map; this is what says whether the entries collide too.
     */
    public static void requireOwnBlock(String structure, BlockPos pos) {
        LEVEL_WIDE_CHECKS.increment();
        recordStructure(structure);

        RegionContext context = TickThread.currentContext();
        if (context == null || context.region().isLevelWide()) {
            return;
        }

        Region region = context.region();
        if (region.covers(region.dimension(), RegionSections.fromBlock(pos))) {
            LEVEL_WIDE_IN_CLAIM.increment();
            return;
        }

        LEVEL_WIDE_OUTSIDE_CLAIM.increment();
        violation("level-wide structure '" + structure + "' at " + pos.toShortString()
                + " outside the claim held", LEVEL_WIDE_VIOLATIONS);
    }

    /** {@return violating level-wide accesses that named ground the caller already owned} */
    public static long levelWideAccessesInClaim() {
        return LEVEL_WIDE_IN_CLAIM.sum();
    }

    /** {@return violating level-wide accesses that named ground the caller did not own} */
    public static long levelWideAccessesOutsideClaim() {
        return LEVEL_WIDE_OUTSIDE_CLAIM.sum();
    }

    /**
     * {@return level-wide-state violations recorded so far}
     *
     * @see #levelWideChecks()
     */
    public static long levelWideViolations() {
        return LEVEL_WIDE_VIOLATIONS.sum();
    }

    /**
     * {@return level-wide-state checks performed so far, passing or not}
     * <p>
     * Read with {@link #levelWideViolations()} and never alone, for the reason in {@link #checks()}
     * — which is not a general principle here but the specific history of this counter.
     */
    public static long levelWideChecks() {
        return LEVEL_WIDE_CHECKS.sum();
    }

    // ---------------------------------------------------------------------------------------
    // Ownership checks.
    //
    // The position and entity parameters are unused in stage 0, where one region owns everything.
    // They are part of the signature from the start on purpose: these methods are called from
    // patched Minecraft classes, and every patched line is rebase cost. Fixing the signatures now
    // means later stages sharpen the check bodies — which live in unpatched engine code — without
    // touching a single call site again.
    // ---------------------------------------------------------------------------------------

    /**
     * Asserts that the calling thread owns the region covering {@code level}.
     */
    public static void ensureOwned(Level level) {
        if (passes(level)) {
            return;
        }

        violation("level " + level.dimension().location());
    }

    /**
     * Records that a check happened and reports whether the calling thread owns {@code level}.
     * <p>
     * Client levels are exempt outright: they are not regionised, and the client thread is not and
     * will never be a tick thread. Reporting them would bury every real finding under noise from a
     * subsystem the engine does not govern.
     */
    private static boolean passes(Level level) {
        CHECKS.increment();
        if (level.isClientSide()) {
            return true;
        }

        RegionContext context = TickThread.currentContext();
        return context != null && context.region().coversLevel(level.dimension());
    }

    /**
     * The section-granular check: does the caller own the specific part of the level it is touching?
     * <p>
     * This is the form that will matter once regions tick independently. A level-wide claim answers
     * yes to every section of its level, so today it behaves exactly as before — but the position is
     * already resolved and compared, so narrowing the claim later changes no call site and no
     * check, only which region gets entered.
     */
    private static boolean passes(Level level, long section) {
        CHECKS.increment();
        if (level.isClientSide()) {
            return true;
        }

        RegionContext context = TickThread.currentContext();
        return context != null && context.region().covers(level.dimension(), section);
    }

    /**
     * Records that a check happened and reports whether the calling thread owns <i>any</i> region.
     */
    private static boolean passesAnyRegion() {
        CHECKS.increment();
        return TickThread.currentContext() != null;
    }

    /**
     * Asserts that the calling thread owns the region covering {@code pos} in {@code level}.
     */
    public static void ensureOwned(Level level, BlockPos pos) {
        if (passes(level, RegionSections.fromBlock(pos))) {
            return;
        }

        violation("block " + pos.toShortString() + " in " + level.dimension().location());
    }

    /**
     * Asserts that the calling thread owns the region covering {@code chunk} in {@code level}.
     */
    public static void ensureOwned(Level level, ChunkPos chunk) {
        if (passes(level, RegionSections.fromChunk(chunk))) {
            return;
        }

        violation("chunk " + chunk + " in " + level.dimension().location());
    }

    /**
     * Depth of the cross-level player transfer the calling thread is performing, if any.
     * <p>
     * A {@code ThreadLocal} rather than a field on {@link TickThread}, because the server thread is
     * a {@code TickThread} but the transfer must also be recognised if it is ever driven from
     * somewhere else — and because the scope is strictly nested and short-lived.
     */
    private static final ThreadLocal<int[]> PLAYER_LEVEL_CHANGE = ThreadLocal.withInitial(() -> new int[1]);

    private static final LongAdder PLAYER_LEVEL_CHANGES = new LongAdder();

    /**
     * Opens the one cross-region operation this engine cannot route through an inbox.
     *
     * <h2>Why players are different</h2>
     * Every other entity changes dimension through {@link
     * net.neoforged.neoforge.tessera.transfer.EntityTransfer}: the original is removed by the
     * region that owns it and a fresh copy is materialised by the region that owns the destination.
     * A player cannot be copied — {@code EntityType.PLAYER} is not instantiable, and a fresh
     * {@code ServerPlayer} would have no connection — so a player's dimension change stays vanilla's
     * single synchronous call, which touches both levels from one thread. Measured on the first
     * player session: two teleports, two violations, one call site at {@code Entity.setRemoved}.
     *
     * <h2>Why that is currently safe, and exactly when it stops being</h2>
     * {@code MinecraftServer.tickChildren} ticks levels in a plain sequential loop, narrowing the
     * claim to each in turn. While one level ticks, <i>no thread is inside any other</i>, so
     * reaching into the destination cannot race with anything. The hazard is real as a model
     * violation and absent as an execution one — today.
     * <p>
     * It becomes real the moment the transfer is driven by a region worker, because then the other
     * workers of the source level <i>are</i> running. That case is not exempted below: it is
     * reported as the violation it would be. So this narrows an unbounded, recurring report down to
     * the single bounded case that is provably benign, and keeps the unsafe variant loud — the same
     * treatment the persistent random sequences got, for the same reason.
     * <p>
     * The permanent fix is to defer the transition to the global phase, where a claim covering both
     * levels is held. That changes player-visible behaviour — the teleport lands a tick later — and
     * is a slice of its own, not something to bolt on from one measurement.
     */
    public static void enterPlayerLevelChange(Entity player) {
        int[] depth = PLAYER_LEVEL_CHANGE.get();
        if (depth[0]++ == 0) {
            PLAYER_LEVEL_CHANGES.increment();

            if (TickThread.isWorker()) {
                violation("cross-level player transfer of " + player.getType().toShortString()
                        + " from a region worker, where the source level's other workers are still running");
            }
        }
    }

    public static void exitPlayerLevelChange() {
        int[] depth = PLAYER_LEVEL_CHANGE.get();
        if (depth[0] > 0) {
            depth[0]--;
        }
    }

    public static long playerLevelChanges() {
        return PLAYER_LEVEL_CHANGES.sum();
    }

    /**
     * Asserts that the calling thread owns the region {@code entity} belongs to.
     */
    public static void ensureOwned(Entity entity) {
        // The bounded exception, and only for the transfer the scope was opened for. An unrelated
        // entity touched during a player's dimension change is still a violation.
        if (PLAYER_LEVEL_CHANGE.get()[0] > 0 && entity instanceof net.minecraft.server.level.ServerPlayer) {
            CHECKS.increment();
            return;
        }

        Level level = entity.level();
        if (passes(level, RegionSections.fromBlock(entity.blockPosition()))) {
            return;
        }

        violation("entity " + entity.getType().toShortString() + " (id " + entity.getId() + ") in " + level.dimension().location());
    }

    /**
     * Asserts that the calling thread owns <i>some</i> region, for call sites that have no level or
     * position at hand.
     * <p>
     * This exists for server-side structures that are level-scoped by construction but hold no
     * reference back to their level — {@code PersistentEntitySectionManager} and {@code LevelTicks}
     * are the current cases. Stage 0 cannot tell the difference, because one region owns
     * everything. Stage 1 can: at that point these call sites need a real region key, which means
     * threading a level reference into those classes. That is a deliberate, known follow-up rather
     * than something to paper over here.
     *
     * The subject is split into a constant description and a detail object so that no string is
     * built on the passing path. These call sites are hot — {@code LevelTicks.schedule} runs for
     * every scheduled block and fluid tick — and a check that allocates per call would be a
     * regression dressed up as a safety feature.
     *
     * @param subject a constant description of what is being touched
     * @param detail  identifying detail, rendered via {@code toString} only when reporting
     */
    public static void ensureOwnedByTickThread(String subject, Object detail) {
        if (passesAnyRegion()) {
            return;
        }

        violation(subject + " " + detail);
    }

    private static void violation(String subject) {
        violation(subject, VIOLATIONS);
    }

    /**
     * Reports a violation and counts it against {@code counter}.
     * <p>
     * One reporting path, several counters. The dedupe by call site, the first-occurrence stack
     * trace and the {@link Policy#STRICT} throw are properties of reporting and must not be
     * duplicated per category; what a violation <i>counts towards</i> is a property of the question
     * that was asked, and must not be shared.
     */
    private static void violation(String subject, LongAdder counter) {
        Policy current = policy;
        if (current == Policy.OFF) {
            return;
        }

        counter.increment();

        Thread thread = Thread.currentThread();
        RegionContext context = TickThread.currentContext();
        String message = "Ownership violation: thread '" + thread.getName() + "' touched " + subject
                + " while holding " + (context == null ? "no region" : context.region().toString());

        String site = callSite();
        if (REPORTED_SITES.putIfAbsent(site, Boolean.TRUE) == null) {
            LOGGER.error("[Tessera] {} — first occurrence at {}", message, site, new OwnershipViolationException(message));
        }

        if (current == Policy.STRICT) {
            throw new OwnershipViolationException(message);
        }
    }

    /**
     * {@return the first stack frame outside the engine, identifying who performed the access}
     */
    private static String callSite() {
        return StackWalker.getInstance()
                .walk(frames -> frames
                        .filter(frame -> !frame.getClassName().startsWith(ENGINE_PACKAGE))
                        .findFirst()
                        .map(frame -> frame.getClassName() + "#" + frame.getMethodName() + ":" + frame.getLineNumber())
                        .orElse("<unknown>"));
    }

    /**
     * Drains {@code region}'s inbox, on the thread that has just taken its claim.
     *
     * <h2>Why this exists separately from {@link #enterLevelRegion}</h2>
     * That method drains the <i>level-wide</i> region only. Sectioned regions — the ones
     * {@code ThreadedRegionizer} creates and the ones cross-region work is addressed to — take their
     * claim in {@code RegionTickLoop}, which took it and never looked at the mail. Their inboxes
     * were therefore write-only, and nothing said so: a feature could post a million messages and
     * see every one of them silently discarded when the region eventually retired. Measured exactly
     * that way — 1 023 655 posted, 0 delivered — and it went unnoticed because the posting counter
     * looked like success.
     * <p>
     * {@code EntityTransfer} was unaffected only by accident: it addresses
     * {@code regionFor(dimension)}, which is the level-wide region.
     * <p>
     * The second consequence was quieter and worse. The regionizer refuses to split a region whose
     * inbox has not drained, because a message carries no indication of which half it belongs to.
     * An inbox that never drains therefore blocks every split of that region for the lifetime of the
     * server; the same run reported eleven deferred splits and zero performed.
     *
     * <h2>Ordering</h2>
     * Called immediately after the claim is taken and before the region does any of its own work, so
     * a message observes the region either fully before or fully after that phase. A region is
     * entered twice per tick — once for its entities, once for its block entities — so a message can
     * land on the boundary between those two phases. That is still a consistent point: the phases
     * are separated by the tick barrier, and no other thread is inside the region at either moment.
     */
    public static void recordInboxDrain(Region region) {
        if (region != null && !region.inbox().isEmpty()) {
            // Timed only when there is mail. An empty-inbox check costs a volatile read and timing
            // it would swamp the phase with a million zero-length samples, which would make the
            // distribution describe the check rather than the work.
            long phase = net.neoforged.neoforge.tessera.tick.RegionTickProfiler.begin();
            MESSAGES_PROCESSED.add(region.inbox().drain(region));
            net.neoforged.neoforge.tessera.tick.RegionTickProfiler.end(
                    net.neoforged.neoforge.tessera.tick.RegionTickProfiler.Phase.INBOX_DRAIN, phase);
        }
    }

    /**
     * {@return ownership violations recorded so far}
     * <p>
     * Exposed for the companion mod's live monitor, which reports the same pair the shutdown
     * summary does but while the server is still up. Read together with {@link #checks()} and never
     * alone: zero violations out of zero checks and zero violations out of millions look identical
     * in a panel, and only one of them is a result.
     */
    public static long violations() {
        return VIOLATIONS.sum();
    }

    /**
     * {@return ownership checks performed so far, passing or not}
     *
     * @see #violations()
     */
    public static long checks() {
        return CHECKS.sum();
    }

    /**
     * Logs the accumulated ownership inventory. Stage 0's acceptance criterion is that this
     * reports zero violations across a full server lifecycle with the target mod set loaded.
     */
    public static void logViolationSummary() {
        long total = VIOLATIONS.sum();
        long checks = CHECKS.sum();
        net.neoforged.neoforge.tessera.ai.ActiveNavigations.logSummary();
        net.neoforged.neoforge.tessera.spawn.RegionizedSpawns.logSummary();
        net.neoforged.neoforge.tessera.tracking.TrackerShadow.logSummary();
        LOGGER.info("[Tessera] {} level-region entries across {} dimension(s): {}",
                REGION_ENTRIES.sum(), ENTERED_DIMENSIONS.size(),
                ENTERED_DIMENSIONS.keySet().stream().map(k -> k.location().toString()).sorted().toList());
        LOGGER.info("[Tessera] {} cross-level player transfer(s), which cannot use the inbox and run synchronously across two levels",
                PLAYER_LEVEL_CHANGES.sum());
        LOGGER.info("[Tessera] {} inbox message(s) delivered across regions; entity transfers: {} begun ({} on a region worker), {} completed",
                MESSAGES_PROCESSED.sum(),
                net.neoforged.neoforge.tessera.transfer.EntityTransfer.initiatedTransfers(),
                net.neoforged.neoforge.tessera.transfer.EntityTransfer.transfersBegunOnWorker(),
                net.neoforged.neoforge.tessera.transfer.EntityTransfer.completedTransfers());
        LOGGER.info("[Tessera] Parallel region ticking: {}{}; {} barrier(s) over {} region task(s)",
                net.neoforged.neoforge.tessera.tick.RegionTickScheduler.isEnabled() ? "on" : "off",
                net.neoforged.neoforge.tessera.tick.RegionTickScheduler.isEnabled()
                        ? " with " + net.neoforged.neoforge.tessera.tick.RegionTickScheduler.workerCount() + " worker(s)"
                        : "",
                net.neoforged.neoforge.tessera.tick.RegionTickScheduler.parallelBatches(),
                net.neoforged.neoforge.tessera.tick.RegionTickScheduler.parallelTasks());
        LOGGER.info("[Tessera] {} level-wide task drain(s) refused under a narrowed claim, {} permitted because the caller was blocked on them",
                GLOBAL_TASKS_REFUSED.sum(), GLOBAL_TASKS_PERMITTED_WHILE_BLOCKED.sum());
        LOGGER.info("[Tessera] {} chunk task(s) run by the barrier for blocked workers — each one would have been a deadlock",
                net.neoforged.neoforge.tessera.tick.RegionTickScheduler.pumpedTasks());
        LOGGER.info("[Tessera] {} append(s) to level-wide lists deferred from region threads", APPENDS_DEFERRED.sum());
        // Block events are region-lifetime state with real migration, and these two numbers are how
        // that migration is checked: one counts events handed to a region other than the one that
        // raised them, the other counts events discarded because their region ceased to exist. A
        // climbing discard count means the migration is losing work rather than moving it.
        LOGGER.info("[Tessera] Block events: {} queued across a region boundary, {} dropped when a region retired",
                net.neoforged.neoforge.tessera.state.RegionizedBlockEvents.crossRegionQueued(),
                net.neoforged.neoforge.tessera.state.RegionizedBlockEvents.droppedOnRetire());
        LOGGER.info("[Tessera] Chunk reads from region threads: {} owned (direct), {} foreign (blocking hand-off) at {} call site(s)",
                OWNED_CHUNK_READS.sum(), FOREIGN_CHUNK_READS.sum(), REPORTED_FOREIGN_READS.size());
        REPORTED_FOREIGN_READS.keySet().stream().sorted().forEach(site -> LOGGER.info("[Tessera]   cross-region read: {}", site));
        LOGGER.info("[Tessera] Owned chunk reads that were not resident: {} (fell back to the blocking load)", OWNED_CHUNK_MISSES.sum());
        LOGGER.info("[Tessera] Foreign-thread assertions met by a region claim: {} vouched, {} refused; {} chunk shortcut(s) reclaimed",
                CLAIMS_VOUCHED.sum(), CLAIMS_REFUSED.sum(), SHORTCUTS_RECLAIMED.sum());
        net.neoforged.neoforge.tessera.tick.RegionTickScheduler.stop();
        LOGGER.info("[Tessera] {} region tick(s) executed, {} entity tick(s) on unowned ground, {} placeless ticker tick(s)",
                net.neoforged.neoforge.tessera.tick.RegionTickLoop.regionTicks(),
                net.neoforged.neoforge.tessera.tick.RegionTickLoop.unownedTicks(),
                net.neoforged.neoforge.tessera.tick.RegionTickLoop.positionlessTickerTicks());
        logPartitionSummary();
        logLevelWideStateSummary();

        if (total == 0) {
            LOGGER.info("[Tessera] No ownership violations across {} check(s).", checks);
            return;
        }

        LOGGER.warn("[Tessera] {} ownership violation(s) across {} check(s), at {} distinct call site(s):",
                total, checks, REPORTED_SITES.size());
        REPORTED_SITES.keySet().stream().sorted().forEach(site -> LOGGER.warn("[Tessera]   {}", site));
    }

    /**
     * Reports the level-wide-state pair, separately from the ownership pair and always.
     * <p>
     * Reported even when both are zero, and that is the point: zero checks is the state this
     * project was in until {@code PoiManager} was found by somebody else's server, and a summary
     * that prints nothing when a detector never ran is indistinguishable from one that ran clean.
     */
    private static void logLevelWideStateSummary() {
        long violations = LEVEL_WIDE_VIOLATIONS.sum();
        long checks = LEVEL_WIDE_CHECKS.sum();

        levelWideByStructure().forEach((structure, count) -> LOGGER.info("[Tessera]   level-wide '{}': {} access(es)", structure, count));

        if (violations == 0) {
            LOGGER.info("[Tessera] Level-wide state: no violations across {} check(s) over {} structure(s).",
                    checks, LEVEL_WIDE_BY_STRUCTURE.size());
            return;
        }

        LOGGER.warn("[Tessera] {} level-wide state violation(s) across {} check(s) — a region worker mutated a structure "
                + "belonging to the whole level; see the first-occurrence traces above.", violations, checks);
        // The line that decides the repair rather than describing the defect. All inside the claim
        // means the contents are already partitioned and only the container is shared; anything
        // outside means partitioning alone would lose those accesses and they need posting.
        LOGGER.warn("[Tessera]   of those, {} named ground the caller owned and {} did not", LEVEL_WIDE_IN_CLAIM.sum(),
                LEVEL_WIDE_OUTSIDE_CLAIM.sum());
    }

    /**
     * Takes ownership of the global region on the calling thread, for the thread's lifetime.
     * <p>
     * Server-wide work outside level ticks — commands, the player list, saving — legitimately
     * spans levels, so it runs under a claim that covers everything. Later stages replace this
     * with a global tick loop that owns only genuinely server-wide state.
     */
    public static void claimGlobalRegion() {
        TickThread.enterRegion(Region.global());
        installChunkListeners();
        net.neoforged.neoforge.tessera.tick.RegionTickScheduler.start();

        TesseraConsole.printBanner(
                net.neoforged.fml.loading.FMLLoader.versionInfo() == null
                        ? "NeoForge"
                        : "NeoForge " + net.neoforged.fml.loading.FMLLoader.versionInfo().neoForgeVersion(),
                net.neoforged.neoforge.tessera.tick.RegionTickScheduler.workerCount(),
                policy.name(),
                net.neoforged.neoforge.tessera.tick.RegionTickScheduler.isEnabled());
        installReadyBanner();
        LOGGER.info("[Tessera] Thread '{}' claimed {} (ownership policy: {}, section = {} chunks, merge radius = {})",
                Thread.currentThread().getName(), Region.global(), policy,
                1 << RegionSections.SHIFT, RegionSections.MERGE_RADIUS);
    }

    /**
     * Feeds the partition from chunk lifecycle events rather than from patched chunk code.
     * <p>
     * The regionizer needs to know which parts of the world are live, and NeoForge already
     * broadcasts exactly that. Using the event bus keeps the entire partition out of the patch set,
     * where it costs nothing on every upstream rebase.
     */
    /**
     * Prints the ready block once the server has finished starting.
     * <p>
     * Separate from vanilla's {@code Done (x.xxxs)}: that says the server is listening, this says
     * what Tessera is going to do to the tick — which is the part worth confirming before letting
     * anyone in, and the part an operator cannot otherwise tell from a boot log.
     */
    private static void installReadyBanner() {
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(
                (net.neoforged.neoforge.event.server.ServerStartedEvent event) -> {
                    int regions = 0;
                    for (ThreadedRegionizer regionizer : REGIONIZERS.values()) {
                        regions += regionizer.regionCount();
                    }
                    TesseraConsole.printReady(
                            regions,
                            net.neoforged.neoforge.tessera.tick.RegionTickScheduler.workerCount(),
                            net.neoforged.neoforge.tessera.tick.RegionTickScheduler.isEnabled(),
                            net.neoforged.neoforge.tessera.tracking.TrackerShadow.enabled());
                });
    }

    /**
     * Records that a chunk has left the level for good, so its section can retire.
     *
     * <h2>Why this exists beside the chunk event</h2>
     * The partition was fed from {@code ChunkEvent}, and the load half already needed a backstop
     * because those events are mod-visible and a modpack that replaces the chunk IO pipeline stops
     * announcing some of its chunks. The unload half never got one, and on ATM10 it turns out
     * {@code ChunkEvent.Unload} does not reach the listener at all: measured over a full run,
     * <b>105 sections added and 0 removed</b>, with the live-chunk count rising by 48 when ground
     * loaded and not falling by one when it went away — while {@code execute if loaded} confirmed
     * the chunks really were gone.
     * <p>
     * A partition that only grows produces no error. It leaks every section a server has ever
     * visited, and — because a region can only split when ground leaves it — it makes splitting
     * impossible. Three attempts at the split scenario failed against this before anyone counted
     * removals, which is the same lesson as the inbox drain: the method was always correct, it was
     * simply never reached.
     * <p>
     * <h2>Why the holder being dropped is not the right moment, and what is</h2>
     * The first version of this hung only on {@code ChunkMap.processUnloads}, where the holder
     * leaves {@code updatingChunkMap}. That is <b>later than the chunk stops being loaded</b>, and
     * on a corridor arrangement the difference is unbounded: a holder survives until its ticket
     * level passes {@code ChunkLevel.MAX_LEVEL}, which is eight levels above {@code FULL}, so any
     * chunk within about ten of a remaining ticket keeps its holder forever. Measured on ATM10 with
     * three force-loaded sections in a row and the middle one released:
     *
     * <pre>
     * execute if loaded  3978, 3980, 3982 -> Test failed   (not loaded, all of them)
     * partition          liveChunks 2536, chunkReleases unchanged, sectionsRemoved unchanged
     * </pre>
     *
     * Sections eight chunks wide against a holder radius of ten: no placement of a force-loaded
     * chunk can ever let a section between two live neighbours retire. Three scenarios were designed
     * around geometry that could not work for this reason.
     * <p>
     * So membership is driven by full status now, from {@code ChunkMap.onFullChunkStatusChange} —
     * the one notification vanilla issues for both directions, on the server thread, inside the
     * chunk tick where a structural change is allowed. {@code processUnloads} still calls this as a
     * backstop and both are idempotent; the important part is that {@link #admitChunk} and this
     * method are now two halves of <b>one</b> predicate rather than two predicates that happened to
     * agree most of the time. That is the same defect as the tracker index's two-predicate
     * divergence, and it went unnoticed for the same reason: both halves were individually correct.
     */
    public static void releaseChunk(ServerLevel level, long chunkKey) {
        CHUNK_RELEASES.increment();
        regionizerFor(level.dimension()).removeChunk(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey));
    }

    /**
     * {@return how many chunk drops {@code ChunkMap.processUnloads} has announced}
     * <p>
     * Paired with {@link ThreadedRegionizer#sectionsRemoved()} on every readout. Releases climbing
     * while sections removed stays flat means the hook is reached and the chunks are landing in
     * sections that other tickets still hold open — which is a statement about the arrangement being
     * tested, not about the engine, and the two are indistinguishable without both numbers.
     */
    public static long chunkReleases() {
        return CHUNK_RELEASES.sum();
    }

    /**
     * Records that a chunk has reached full status, bringing its section into the partition.
     *
     * <h2>Why this exists beside {@code ChunkEvent.Load}</h2>
     * Not because the event is unreliable — {@link #installChunkListeners} already covers that — but
     * because it is the wrong half of a pair. The event fires once, when a proto-chunk is converted
     * into a {@code LevelChunk}. A chunk that is later demoted below {@code FULL} and then promoted
     * again reuses the same {@code LevelChunk} and never fires it a second time, so a partition that
     * releases on demotion and admits on the event would lose that ground permanently. Admission and
     * release have to be driven by the same predicate or they drift, and this is that predicate's
     * positive half.
     *
     * @see #releaseChunk
     */
    public static void admitChunk(ServerLevel level, long chunkKey) {
        CHUNK_ADMISSIONS.increment();
        regionizerFor(level.dimension()).addChunk(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey));
    }

    /** {@return how many full-status arrivals have been announced} */
    public static long chunkAdmissions() {
        return CHUNK_ADMISSIONS.sum();
    }

    private static void installChunkListeners() {
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(
                (net.neoforged.neoforge.event.level.ChunkEvent.Load event) -> {
                    if (event.getLevel() instanceof ServerLevel level) {
                        ChunkPos pos = event.getChunk().getPos();
                        regionizerFor(level.dimension()).addChunk(pos.x, pos.z);
                    }
                });

        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(
                (net.neoforged.neoforge.event.level.ChunkEvent.Unload event) -> {
                    if (event.getLevel() instanceof ServerLevel level) {
                        ChunkPos pos = event.getChunk().getPos();
                        regionizerFor(level.dimension()).removeChunk(pos.x, pos.z);
                    }
                });
    }

    /**
     * {@return the partition for {@code dimension}, creating it on first use}
     */
    public static ThreadedRegionizer regionizerFor(ResourceKey<Level> dimension) {
        return REGIONIZERS.computeIfAbsent(dimension, ThreadedRegionizer::new);
    }

    /**
     * Reports the shape of every partition and checks each one against its own invariant.
     */
    public static void logPartitionSummary() {
        if (REGIONIZERS.isEmpty()) {
            LOGGER.info("[Tessera] No partitions were built.");
            return;
        }

        int totalProblems = 0;
        for (ThreadedRegionizer regionizer : REGIONIZERS.values()) {
            LOGGER.info("[Tessera] Partition {} | {} chunk release(s) announced", regionizer.summary(), CHUNK_RELEASES.sum());
            totalProblems += regionizer.verifyInvariants();
        }

        if (totalProblems == 0) {
            LOGGER.info("[Tessera] All partitions satisfy the merge-radius invariant.");
        } else {
            LOGGER.error("[Tessera] {} partition defect(s) found — the partition is not sound", totalProblems);
        }
    }

    /**
     * Narrows the calling thread's ownership to {@code level} for the duration of its tick.
     * <p>
     * From here until {@link #exitLevelRegion()}, touching any <i>other</i> level is a violation.
     * That is the entire point of this stage: vanilla and mods do reach across levels during a
     * level tick — portal transfers, cross-dimension mod logic, the dragon fight — and each of
     * those is an interaction that a regionised engine cannot perform synchronously. Cataloguing
     * them is what tells the region scheduler which transfers it has to support.
     */
    public static void enterLevelRegion(ServerLevel level) {
        ResourceKey<Level> dimension = level.dimension();
        Region region = regionFor(dimension);

        // Positive control, once per dimension. A null result from a detector nobody validated is
        // worth nothing: "no cross-level access happened" and "the narrowing never ran, so the
        // global claim covered everything" produce an identical empty log. This line proves the
        // narrowing actually happens for this dimension, and that the resulting region answers
        // yes to its own dimension and no to a foreign one.
        if (ENTERED_DIMENSIONS.putIfAbsent(dimension, Boolean.TRUE) == null) {
            ResourceKey<Level> probe = dimension.equals(Level.OVERWORLD) ? Level.END : Level.OVERWORLD;
            LOGGER.info("[Tessera] First region entry for {}: covers self={}, covers {}={}",
                    dimension.location(), region.coversLevel(dimension), probe.location(), region.coversLevel(probe));
        }

        REGION_ENTRIES.increment();

        // The shutdown summary is taken after the world has unloaded, when every partition is
        // empty by definition — it reports the teardown, not the shape the world actually had.
        // Sampling while the server is running is the only way to see the peak, which is the
        // number that decides whether region parallelism can pay off here at all.
        if (!simpleConsole && PARTITION_SAMPLE_TICKER.incrementAndGet() % PARTITION_SAMPLE_INTERVAL == 0) {
            for (ThreadedRegionizer regionizer : REGIONIZERS.values()) {
                if (regionizer.regionCount() > 0) {
                    LOGGER.info("[Tessera] Partition {} | {} chunk release(s) announced", regionizer.summary(), CHUNK_RELEASES.sum());
                }
            }
        }

        TickThread.enterRegion(region);

        // Mail is processed here, immediately after ownership is taken and before the region does
        // any of its own work. That ordering matters: a message posted by another region observes
        // this one either fully before or fully after its tick, never midway through it.
        if (!region.inbox().isEmpty()) {
            MESSAGES_PROCESSED.add(region.inbox().drain(region));
        }
    }

    /**
     * Restores the ownership held before {@link #enterLevelRegion}. Always call from a
     * {@code finally} block.
     */
    public static void exitLevelRegion() {
        TickThread.exitRegion();
    }

    /**
     * {@return the region covering {@code dimension}, creating it on first use}
     */
    public static Region regionFor(ResourceKey<Level> dimension) {
        return LEVEL_REGIONS.computeIfAbsent(dimension, Region::forLevel);
    }

    private static Policy readPolicyProperty() {
        String raw = System.getProperty(POLICY_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return Policy.LOG;
        }

        try {
            return Policy.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            LOGGER.error("[Tessera] Unknown value '{}' for -D{}; falling back to LOG", raw, POLICY_PROPERTY);
            return Policy.LOG;
        }
    }
}
