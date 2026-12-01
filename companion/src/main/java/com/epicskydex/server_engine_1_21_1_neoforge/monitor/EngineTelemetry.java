package com.epicskydex.server_engine_1_21_1_neoforge.monitor;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.spawn.RegionizedSpawns;
import net.neoforged.neoforge.tessera.tick.RegionTickLoop;
import net.neoforged.neoforge.tessera.tick.RegionTickProfiler;
import net.neoforged.neoforge.tessera.tick.RegionTickScheduler;
import net.neoforged.neoforge.tessera.tracking.TrackerShadow;
import net.neoforged.neoforge.tessera.transfer.EntityTransfer;

/**
 * Reads the engine's live counters for the monitor.
 *
 * <h2>Why this is a separate class</h2>
 * Every field below is real. None of it is derived, smoothed or estimated, and nothing here invents
 * a number the engine does not keep — the predecessor proof-of-concept's panel reported a
 * "circuit breaker state", a suspended-entity count and a synchronised-type list, and none of those
 * concepts exist in this architecture. Displaying them would have meant either fabricating them or
 * porting the machinery that made them true, and that machinery is the design this engine exists to
 * replace.
 *
 * <h2>Running without the fork</h2>
 * The companion mod compiles against the fork's engine jar but can be dropped into a stock NeoForge
 * server, where none of these classes exist. Every accessor is therefore guarded by
 * {@link #available()}, which is resolved once. The guard is not decoration: the panel is the
 * clearest way to discover that the fork was not the jar that actually launched.
 */
public final class EngineTelemetry {
    private static final boolean AVAILABLE = resolveAvailable();

    private EngineTelemetry() {}

    /** {@return whether this server is running the forked NeoForge that carries the engine} */
    public static boolean available() {
        return AVAILABLE;
    }

    private static boolean resolveAvailable() {
        try {
            Class.forName("net.neoforged.neoforge.tessera.Tessera", false,
                    EngineTelemetry.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // --- ownership -------------------------------------------------------------------------

    /** {@return the current ownership policy, or {@code "n/a"}} */
    public static String policy() {
        return AVAILABLE ? Tessera.policy().name() : "n/a";
    }

    /**
     * {@return ownership violations recorded so far, or -1 without the engine}
     * <p>
     * Meaningless without {@link #checks()} beside it, which is why the panel always prints the
     * pair: zero violations out of zero checks is not a pass.
     */
    public static long violations() {
        return AVAILABLE ? Tessera.violations() : -1;
    }

    /** {@return ownership checks performed so far, passing or not, or -1 without the engine} */
    public static long checks() {
        return AVAILABLE ? Tessera.checks() : -1;
    }

    /**
     * {@return violations of the level-wide-state rule, or -1 without the engine}
     * <p>
     * A different question from {@link #violations()} and deliberately a different number. That one
     * asks whether a thread wrote ground it does not own; this asks whether a region worker mutated
     * a structure belonging to the whole level — the {@code PoiManager} village graph and the POI
     * section storage under it. One counter for both would let a busy villager server bury a block
     * violation under a million POI reports.
     */
    public static long levelWideViolations() {
        return AVAILABLE ? Tessera.levelWideViolations() : -1;
    }

    /** {@return level-wide-state checks performed so far, passing or not, or -1 without the engine} */
    public static long levelWideChecks() {
        return AVAILABLE ? Tessera.levelWideChecks() : -1;
    }

    /**
     * {@return violating level-wide accesses that named ground the caller already owned}
     * <p>
     * The pair below decides how the POI defect gets repaired rather than describing it. All inside
     * the claim means only the container is shared and it partitions; anything outside means those
     * accesses have to be posted to the owning region instead.
     */
    public static long levelWideAccessesInClaim() {
        return AVAILABLE ? Tessera.levelWideAccessesInClaim() : -1;
    }

    /** {@return violating level-wide accesses that named ground the caller did not own} */
    public static long levelWideAccessesOutsideClaim() {
        return AVAILABLE ? Tessera.levelWideAccessesOutsideClaim() : -1;
    }

    // --- chunk reads -----------------------------------------------------------------------

    /** {@return chunk reads answered directly because the caller owned the chunk}. */
    public static long ownedChunkReads() {
        return AVAILABLE ? Tessera.ownedChunkReads() : -1;
    }

    /** {@return owned reads that still had to load the chunk and therefore blocked}. */
    public static long ownedChunkMisses() {
        return AVAILABLE ? Tessera.ownedChunkMisses() : -1;
    }

    /** {@return reads handed to the server thread because the caller did not own the chunk}. */
    public static long foreignChunkReads() {
        return AVAILABLE ? Tessera.foreignChunkReads() : -1;
    }

    /** {@return C2ME shortcuts taken back so that ownership governs the read again}. */
    public static long shortcutsReclaimed() {
        return AVAILABLE ? Tessera.shortcutsReclaimed() : -1;
    }

    /** {@return off-thread accesses vouched for at another mod's thread assertion}. */
    public static long claimsVouched() {
        return AVAILABLE ? Tessera.claimsVouched() : -1;
    }

    // --- parallelism -----------------------------------------------------------------------

    /** {@return whether parallel region ticking is switched on}. */
    public static boolean parallelEnabled() {
        return AVAILABLE && RegionTickScheduler.isEnabled();
    }

    /** {@return the size of the region worker pool}. */
    public static int workerCount() {
        return AVAILABLE ? RegionTickScheduler.workerCount() : 0;
    }

    /**
     * {@return completed tick barriers}
     * <p>
     * Read this before anything else on the panel. Zero means no region worker has run this
     * session, and nothing displayed below it says anything about parallelism — one player produces
     * one region, and dispatch needs at least two regions holding ticking entities in the same tick.
     */
    public static long barriers() {
        return AVAILABLE ? RegionTickScheduler.parallelBatches() : -1;
    }

    /** {@return region tasks dispatched to workers across all barriers}. */
    public static long regionTasks() {
        return AVAILABLE ? RegionTickScheduler.parallelTasks() : -1;
    }

    /** {@return chunk tasks the barrier ran on behalf of a blocked worker — each one a hang avoided}. */
    public static long pumpedTasks() {
        return AVAILABLE ? RegionTickScheduler.pumpedTasks() : -1;
    }

    // --- ticking ---------------------------------------------------------------------------

    /** {@return region ticks executed}. */
    public static long regionTicks() {
        return AVAILABLE ? RegionTickLoop.regionTicks() : -1;
    }

    /** {@return entity ticks on ground no region owns; this must stay at zero}. */
    public static long unownedTicks() {
        return AVAILABLE ? RegionTickLoop.unownedTicks() : -1;
    }

    /**
     * {@return ticks of block entities that report no position}
     * <p>
     * Counted apart from {@link #unownedTicks()} on purpose. Lithium parks idle block entities
     * behind a placeholder with no position; those cannot belong to a region and are not a defect.
     * One counter fed by both situations once cost a full session's worth of wrong conclusions.
     */
    public static long positionlessTickerTicks() {
        return AVAILABLE ? RegionTickLoop.positionlessTickerTicks() : -1;
    }

    /**
     * {@return tickers left unowned because vanilla would not tick their ground either}
     * <p>
     * The counter that says the partition declined to follow the ticker list onto ground the world
     * has let go. Read beside the adoption breakdown: this climbing while adoptions stay flat is the
     * intended state.
     */
    public static long tickersNotTicking() {
        return AVAILABLE ? RegionTickLoop.tickersNotTicking() : -1;
    }

    // --- profile ---------------------------------------------------------------------------

    /** {@return one row per tick phase, merged across every region thread; empty without the engine} */
    public static java.util.List<RegionTickProfiler.PhaseReport> tickProfile() {
        return AVAILABLE ? RegionTickProfiler.report() : java.util.List.of();
    }

    /**
     * {@return entity CPU time divided by the whole wall time the server thread spent in the barrier}
     * <p>
     * How many workers were busy while the barrier held — but a <b>lower bound</b>, because the
     * barrier both waits and runs chunk tasks for blocked workers, so its wall time holds work this
     * ratio's numerator does not. Read it beside {@link #tickPumpShare()}, which says how much of the
     * denominator was that work, and {@link #tickDispatchParallelism()}, which leaves it out.
     */
    public static double tickParallelism() {
        return AVAILABLE ? RegionTickProfiler.parallelism() : 0.0;
    }

    /**
     * {@return entity CPU time divided by the barrier wall time that was not chunk work}
     * <p>
     * The same ratio with the pumping removed from the denominator, which makes it a statement about
     * dispatch alone. This is the one to argue from; {@link #tickParallelism()} is kept unchanged
     * because it is the number the handover published.
     */
    public static double tickDispatchParallelism() {
        return AVAILABLE ? RegionTickProfiler.dispatchParallelism() : 0.0;
    }

    /**
     * {@return the fraction of barrier wall time spent running chunk tasks for blocked workers}
     * <p>
     * Which of two opposite readings a low parallelism is. Near zero: the barrier was genuinely idle
     * and dispatch is not paying for itself. Substantial: the barrier was working, and the response
     * is to look at the chunk system rather than at dispatch.
     */
    public static double tickPumpShare() {
        return AVAILABLE ? RegionTickProfiler.pumpShare() : 0.0;
    }

    /** {@return the barrier's wall time split into work, probing, waiting and what is left over} */
    public static RegionTickProfiler.BarrierBreakdown tickBarrierBreakdown() {
        return AVAILABLE
                ? RegionTickProfiler.barrierBreakdown()
                : new RegionTickProfiler.BarrierBreakdown(0L, 0L, 0L, 0L, 0L, 0L);
    }

    /**
     * {@return how many samples the barrier's pump phase recorded since the profile was cleared}
     * <p>
     * The witness for {@link #pumpedTasksSinceReset()}: both are incremented on the same branch and
     * both are rebased by the same reset, so the two must agree. A divergence means the phase is
     * timing something other than a task that ran.
     * <p>
     * It must be compared against the <i>since-reset</i> count and not {@link #pumpedTasks()}, which
     * is cumulative since boot. Comparing it against the wrong one is what this pairing did first,
     * and it reported a 60 133-task divergence on a run where nothing was wrong.
     */
    public static long pumpSamples() {
        return AVAILABLE ? RegionTickProfiler.count(RegionTickProfiler.Phase.BARRIER_PUMP) : -1;
    }

    /** {@return chunk tasks the barrier ran for blocked workers since the profile was cleared} */
    public static long pumpedTasksSinceReset() {
        return AVAILABLE ? RegionTickScheduler.pumpedTasksSinceProfileReset() : -1;
    }

    /**
     * {@return the queue latency and the work a region task does outside its entity phase}
     * <p>
     * The two candidate explanations for a barrier that outlasts the work inside it, separated:
     * {@code queueWait} is the thread scheduler, {@code hiddenWork} is this engine. They need
     * different projects, and before this existed they were one unnamed 3–8 ms.
     */
    public static RegionTickProfiler.DispatchCost dispatchCost() {
        return AVAILABLE
                ? RegionTickProfiler.dispatchCost()
                : new RegionTickProfiler.DispatchCost(0L, 0L, 0L, 0L, 0L, 0L);
    }

    /**
     * {@return barriers that finished before the spin budget ran out}
     * <p>
     * Paired with {@link #parkFallbackBarriers()}: the two together are every barrier, and their
     * ratio is what says whether spinning caught the wait. Spin time on its own cannot — a barrier
     * that spun a millisecond and then parked fourteen shows a healthy spin beside the same sleep.
     */
    public static long spinResolvedBarriers() {
        return AVAILABLE ? RegionTickScheduler.spinResolvedBarriers() : -1;
    }

    /** {@return barriers that spent their spin budget and parked anyway} */
    public static long parkFallbackBarriers() {
        return AVAILABLE ? RegionTickScheduler.parkFallbackBarriers() : -1;
    }

    /**
     * {@return the spin budget in nanoseconds; 0 means the barrier parks immediately, as before}
     * <p>
     * Derived from {@link #slowestTaskEstimateNanos()} unless pinned by hand, and the two are shown
     * together because a budget alone cannot be told from a constant. A constant is what this was:
     * one millisecond from clean-room measurements, which caught 1 barrier of 4 201 on a modpack
     * whose regions are three times heavier.
     */
    public static long spinBudgetNanos() {
        return AVAILABLE ? RegionTickScheduler.spinBudgetNanos() : 0L;
    }

    /** {@return the smoothed slowest-region-task estimate the spin budget is derived from} */
    public static long slowestTaskEstimateNanos() {
        return AVAILABLE ? RegionTickScheduler.slowestTaskEstimateNanos() : 0L;
    }

    /** {@return region tasks handed to workers since the profile was cleared} */
    public static long dispatchedTasksSinceReset() {
        return AVAILABLE ? RegionTickScheduler.parallelTasksSinceProfileReset() : -1;
    }

    /** {@return queue-wait samples recorded since the profile was cleared; the witness for above} */
    public static long queueWaitSamples() {
        return AVAILABLE ? RegionTickProfiler.count(RegionTickProfiler.Phase.QUEUE_WAIT) : -1;
    }

    /** Clears the profile, so a measurement can be scoped to one experiment. */
    public static void resetTickProfile() {
        if (AVAILABLE) {
            RegionTickProfiler.reset();
        }
    }

    // --- transfers -------------------------------------------------------------------------

    /** {@return cross-level entity transfers begun}. */
    public static long transfersBegun() {
        return AVAILABLE ? EntityTransfer.initiatedTransfers() : -1;
    }

    /** {@return transfers begun on a region worker rather than the server thread}. */
    public static long transfersOnWorker() {
        return AVAILABLE ? EntityTransfer.transfersBegunOnWorker() : -1;
    }

    /**
     * {@return transfers that materialised in the destination level}
     * <p>
     * Must equal {@link #transfersBegun()}. A transfer that posts but never arrives loses the
     * entity silently, which is why both halves are counted rather than just the initiation.
     */
    public static long transfersCompleted() {
        return AVAILABLE ? EntityTransfer.completedTransfers() : -1;
    }

    // --- spawns ----------------------------------------------------------------------------

    /**
     * {@return spawns handed to the region owning the ground they landed on}
     * <p>
     * Vanilla's {@code NaturalSpawner} walks a pack's position past the chunk it was called for, so
     * a pack starting near a region edge lands outside it. Rather than writing into another
     * region's entity storage, those spawns go through that region's inbox. Zero on a single-region
     * server is normal; zero with several regions and players near their borders means the routing
     * is not being reached.
     */
    public static long spawnsRouted() {
        return AVAILABLE ? RegionizedSpawns.routed() : -1;
    }

    /**
     * {@return routed spawns that arrived on the owning thread}
     * <p>
     * Must equal {@link #spawnsRouted()}. A shortfall is a mob that was deferred and then lost,
     * which is invisible in play — the same pairing as {@link #transfersCompleted()} and for the
     * same reason.
     */
    public static long spawnsApplied() {
        return AVAILABLE ? RegionizedSpawns.applied() : -1;
    }

    /**
     * {@return routed spawns whose entity was gone by the time the message ran}
     * <p>
     * Not a defect on its own: a tick passes before delivery and something may legitimately discard
     * the entity in it. It is shown because a number that grows with the routed count would mean the
     * one tick of latency is being noticed by something.
     */
    public static long spawnsAbandoned() {
        return AVAILABLE ? RegionizedSpawns.abandoned() : -1;
    }

    /** {@return spawns that belonged to the claim the caller already held}. */
    public static long spawnsLocal() {
        return AVAILABLE ? RegionizedSpawns.local() : -1;
    }

    /** {@return spawns on ground no region owns, inserted where they were requested}. */
    public static long spawnsUnattributed() {
        return AVAILABLE ? RegionizedSpawns.unattributed() : -1;
    }

    /**
     * {@return spawns requested by a thread holding no claim at all}
     * <p>
     * The counter that disambiguates an ownership violation at {@code ServerLevel.addEntity}. That
     * assertion fails for two unrelated reasons — no claim held, or a claim that does not cover the
     * ground — and reports the same line for both. Without this beside
     * {@link #spawnsUnattributed()} there is no way to tell which happened, and the two need
     * different answers.
     */
    public static long spawnsUnclaimed() {
        return AVAILABLE ? RegionizedSpawns.unclaimed() : -1;
    }

    /** {@return adds that never reached the router — players, and client levels}. */
    public static long spawnsExempt() {
        return AVAILABLE ? RegionizedSpawns.exempt() : -1;
    }

    /** {@return inserts that were themselves the delivery of a previously posted spawn}. */
    public static long spawnsDelivered() {
        return AVAILABLE ? RegionizedSpawns.delivered() : -1;
    }

    /**
     * {@return deliveries that arrived to find their ground had left the partition}
     * <p>
     * The explanation for the ownership violations at {@code ServerLevel.addEntity}, and it should
     * track them one for one. A divergence means something else reaches that assertion.
     */
    public static long spawnsGroundRetired() {
        return AVAILABLE ? RegionizedSpawns.groundRetiredUnderDelivery() : -1;
    }

    /**
     * {@return deliveries that arrived about a different section than they were posted for}
     * <p>
     * The subject moved between posting and delivery. Read against {@code Delivered}: equal means
     * every routed spawn arrived somewhere other than where it was addressed, so the routing
     * decision is stale rather than the ground.
     */
    public static long spawnsDeliveredElsewhere() {
        return AVAILABLE ? RegionizedSpawns.deliveredElsewhere() : -1;
    }

    // --- partition -------------------------------------------------------------------------

    /** One level's share of the partition. */
    public record LevelPartition(String dimension, int regions, int sections, int entities) {}

    /** {@return the partition of {@code level} right now}. */
    public static LevelPartition partitionOf(ServerLevel level) {
        String name = level.dimension().location().toString();
        int entities = 0;
        for (var ignored : level.getAllEntities()) {
            entities++;
        }
        if (!AVAILABLE) {
            return new LevelPartition(name, -1, -1, entities);
        }
        ResourceKey<Level> key = level.dimension();
        ThreadedRegionizer regionizer = Tessera.regionizerFor(key);
        return new LevelPartition(name, regionizer.regionCount(), regionizer.sectionCount(), entities);
    }

    /**
     * Everything the partition knows about one level, in the pairs it has to be read in.
     * <p>
     * {@code sectionsAdded} without {@code sectionsRemoved} is the shape of the leak that made
     * splitting impossible for the first three attempts at the split scenario — a partition that only
     * grows looks exactly like a busy server until someone subtracts. {@code chunkReleases} without
     * {@code sectionsRemoved} separates "the unload hook is never reached" from "it is reached and
     * the chunks land in sections other tickets still hold open", which are the same log line and
     * completely different problems.
     */
    public record PartitionDetail(
            String dimension,
            int regions,
            int sections,
            int largestRegion,
            int liveChunks,
            long merges,
            long splits,
            long splitsDeferred,
            long adoptions,
            long sectionsAdded,
            long sectionsRemoved,
            long chunkAdmissions,
            long chunkReleases,
            String adoptionBreakdown,
            int defects) {}

    /** {@return the full partition state of {@code level}, defects included} */
    public static PartitionDetail partitionDetailOf(ServerLevel level) {
        String name = level.dimension().location().toString();
        if (!AVAILABLE) {
            return new PartitionDetail(name, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, "n/a", -1);
        }

        ThreadedRegionizer regionizer = Tessera.regionizerFor(level.dimension());
        int largest = 0;
        for (var region : regionizer.regions()) {
            largest = Math.max(largest, region.sectionCount());
        }

        // Checked here rather than reported from a cache: a disconnected region is what a deferred
        // split leaves behind, and nothing retries one. The command is the only moment anybody asks.
        return new PartitionDetail(
                name,
                regionizer.regionCount(),
                regionizer.sectionCount(),
                largest,
                regionizer.liveChunkCount(),
                regionizer.merges(),
                regionizer.splits(),
                regionizer.splitsDeferred(),
                regionizer.adoptions(),
                regionizer.sectionsAdded(),
                regionizer.sectionsRemoved(),
                Tessera.chunkAdmissions(),
                Tessera.chunkReleases(),
                regionizer.adoptionBreakdown(),
                regionizer.verifyInvariants());
    }

    /**
     * The watcher index's migration counters, which otherwise only appear in the shutdown summary.
     * <p>
     * {@code merged} and {@code splitMoves} are the two that have never moved on a running server.
     * Reading them once per run, after the world has already torn itself down, is one measurement per
     * boot; reading them here is one per experiment.
     */
    public record TrackerIndexDetail(
            boolean enabled,
            long comparisons,
            long outsidePartition,
            long transitions,
            long merged,
            long splitMoves,
            long retired,
            long orphaned,
            long seeded) {}

    /** {@return the shadow's index counters for {@code level}, or a disabled marker} */
    public static TrackerIndexDetail trackerIndexOf(ServerLevel level) {
        if (!AVAILABLE || !TrackerShadow.enabled()) {
            return new TrackerIndexDetail(false, -1, -1, -1, -1, -1, -1, -1, -1);
        }

        TrackerShadow shadow = TrackerShadow.of(level);
        var index = shadow.index();
        return new TrackerIndexDetail(
                true,
                shadow.comparisons(),
                shadow.outsidePartition(),
                index.transitions(),
                index.merged(),
                index.splitMoves(),
                index.retired(),
                index.orphaned(),
                index.seeded());
    }

    /** {@return total live regions across every level the server has loaded}. */
    public static int totalRegions(MinecraftServer server) {
        if (!AVAILABLE || server == null) {
            return -1;
        }
        int total = 0;
        for (ServerLevel level : server.getAllLevels()) {
            total += Tessera.regionizerFor(level.dimension()).regionCount();
        }
        return total;
    }

    /** {@return total entities across every level the server has loaded}. */
    public static int totalEntities(MinecraftServer server) {
        if (server == null) {
            return 0;
        }
        int total = 0;
        for (ServerLevel level : server.getAllLevels()) {
            for (var ignored : level.getAllEntities()) {
                total++;
            }
        }
        return total;
    }
}
