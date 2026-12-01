package com.epicskydex.server_engine_1_21_1_neoforge.command;

import com.epicskydex.server_engine_1_21_1_neoforge.guard.CallSiteVerifier;
import com.epicskydex.server_engine_1_21_1_neoforge.guard.OptimizerGuard;
import com.epicskydex.server_engine_1_21_1_neoforge.guard.ProtectedCallSite;
import com.epicskydex.server_engine_1_21_1_neoforge.monitor.CpuMonitor;
import com.epicskydex.server_engine_1_21_1_neoforge.monitor.EngineTelemetry;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.tessera.Tessera;

/**
 * {@code /tessera} — the live monitor and the engine's own diagnostics.
 *
 * <h2>Subcommands</h2>
 * <ul>
 *   <li>{@code monitor} (alias {@code status}) — the live monitor panel</li>
 *   <li>{@code info} — configuration, optimizer detection, call-site verification</li>
 *   <li>{@code regions} — the partition, per level</li>
 *   <li>{@code partition} — every partition and watcher-index counter, as {@code key=value}</li>
 *   <li>{@code profile} [{@code reset}] — where a region tick's time goes, per phase</li>
 *   <li>{@code stats entity [count]} — the heaviest entity types</li>
 *   <li>{@code callsites} — every protected call site and its verdict</li>
 *   <li>{@code policy &lt;OFF|LOG|STRICT&gt;} — change ownership enforcement at runtime</li>
 * </ul>
 *
 * <h2>What is deliberately not here</h2>
 * The proof-of-concept this panel comes from also had {@code sync add/remove/list},
 * {@code toggle}/{@code forceSync} and {@code profile}/{@code hotspots}. The first three drove an
 * entity-level synchronisation registry and an adaptive circuit breaker, neither of which exists
 * here: this engine partitions the world rather than classifying entities, and there is no
 * fall-back-to-synchronous mode to flip because a region either owns its ground or does not. A
 * command that pretended to toggle something inert would be worse than its absence.
 * <p>
 * {@code policy} is the one genuine runtime switch and it is real —
 * {@link Tessera#setPolicy} is how a run moves between inventorying violations and throwing
 * on them.
 * <p>
 * {@code profile} was on that list too, with the note that it needed a hook inside the ticking loop
 * and the ticking loop lives in the fork. It has one now: {@code RegionTickProfiler} times the phase
 * boundaries the region tick already had, and this command only reads them. {@code hotspots} — a
 * per-block-entity breakdown — is still absent, and would need a hook per ticker rather than per
 * phase, which is a cost that has to be justified by what {@code profile} shows first.
 *
 * <h2>Registry safety</h2>
 * Only vanilla Brigadier argument types are used. The command tree is synchronised to every client
 * that joins, and a custom argument type would be an unknown entry a vanilla client cannot parse —
 * the same class of mistake as this mod registering a block, which once refused the first join
 * attempt outright.
 */
public final class TesseraCommand {
    private TesseraCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("tessera")
                .requires(source -> source.hasPermission(2))

                .executes(context -> sendPanel(context.getSource()))

                // The headline command. `monitor` is the name to teach; `status` stays as an alias
                // because it is what the proof-of-concept used and muscle memory outlives a rename.
                .then(Commands.literal("monitor")
                        .executes(context -> sendPanel(context.getSource())))

                .then(Commands.literal("status")
                        .executes(context -> sendPanel(context.getSource())))

                .then(Commands.literal("info")
                        .executes(context -> sendInfo(context.getSource())))

                .then(Commands.literal("regions")
                        .executes(context -> sendRegions(context.getSource())))

                .then(Commands.literal("partition")
                        .executes(context -> sendPartition(context.getSource())))

                .then(Commands.literal("profile")
                        .executes(context -> sendProfile(context.getSource()))
                        .then(Commands.literal("reset")
                                .executes(context -> resetProfile(context.getSource()))))

                .then(Commands.literal("callsites")
                        .executes(context -> sendCallSites(context.getSource())))

                .then(Commands.literal("stats")
                        .executes(context -> {
                            context.getSource().sendSuccess(() -> Component.literal(
                                    "§6[Tessera] Stats§r\n§7Usage: §r/tessera stats entity [count]"), false);
                            return 1;
                        })
                        .then(Commands.literal("entity")
                                .executes(context -> sendEntityStats(context.getSource(), 10))
                                .then(Commands.argument("count", IntegerArgumentType.integer(1, 50))
                                        .executes(context -> sendEntityStats(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "count"))))))

                .then(Commands.literal("policy")
                        .executes(context -> {
                            context.getSource().sendSuccess(() -> Component.literal(
                                    "§6[Tessera] §7Ownership policy is §r" + EngineTelemetry.policy()
                                            + "\n§7Usage: §r/tessera policy <OFF|LOG|STRICT>"), false);
                            return 1;
                        })
                        .then(Commands.argument("policy", StringArgumentType.word())
                                .executes(context -> setPolicy(
                                        context.getSource(),
                                        StringArgumentType.getString(context, "policy"))))));
    }

    private static int sendPanel(CommandSourceStack source) {
        if (!CpuMonitor.initialised()) {
            source.sendFailure(Component.literal(
                    "§c[Tessera] The monitor has not been initialised — no samples have been taken."));
            return 0;
        }
        String panel = CpuMonitor.statusPanel(source.getServer());
        source.sendSuccess(() -> Component.literal(panel), false);
        return 1;
    }

    private static int sendInfo(CommandSourceStack source) {
        StringBuilder sb = new StringBuilder("§6[Tessera] Info§r\n");

        sb.append("§7Engine present:§r ").append(yesNo(EngineTelemetry.available()));
        if (!EngineTelemetry.available()) {
            sb.append(" §c— this is stock NeoForge, not the fork. Nothing below is being enforced.§r");
        }
        sb.append('\n');

        sb.append("§7Ownership policy:§r ").append(EngineTelemetry.policy()).append('\n');
        sb.append("§7Parallel ticking:§r ").append(EngineTelemetry.parallelEnabled() ? "§aon§r" : "§eoff§r")
                .append(" §7with§r ").append(EngineTelemetry.workerCount()).append(" §7worker(s)§r\n");

        sb.append("§7Call sites:§r ").append(CallSiteVerifier.statusLine()).append('\n');

        List<OptimizerGuard.Detection> detections = OptimizerGuard.scan();
        if (detections.isEmpty()) {
            sb.append("§7Optimizers:§r §anone detected§r\n");
        } else {
            sb.append("§7Optimizers:§r\n");
            for (OptimizerGuard.Detection detection : detections) {
                sb.append("  §7- §r").append(detection.optimizer().displayName())
                        .append(" §8(").append(detection.foundModId()).append(")§r ")
                        .append(detection.allowed() ? "§epermitted by override§r" : "§crefused§r")
                        .append('\n');
            }
        }

        long barriers = EngineTelemetry.barriers();
        if (barriers == 0) {
            sb.append("§e Note: 0 barriers this session. No region worker has run, so nothing here says\n")
                    .append("§e anything about parallelism — dispatch needs two regions ticking entities at once.§r");
        }
        String text = sb.toString();
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int sendRegions(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        StringBuilder sb = new StringBuilder("§6[Tessera] Partition§r\n");
        for (ServerLevel level : server.getAllLevels()) {
            EngineTelemetry.LevelPartition partition = EngineTelemetry.partitionOf(level);
            sb.append(String.format(Locale.ROOT, "§7 %-34s §rregions §f%-5s §7sections §f%-6s §7entities §f%d\n",
                    partition.dimension(),
                    partition.regions() < 0 ? "n/a" : Integer.toString(partition.regions()),
                    partition.sections() < 0 ? "n/a" : Integer.toString(partition.sections()),
                    partition.entities()));
        }
        sb.append("§8 Regions merge within one section (8 chunks = 128 blocks), so areas closer than\n");
        sb.append("§8 256 blocks are one region and tick on one thread by construction.§r");
        String text = sb.toString();
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    /**
     * Every partition counter, in {@code key=value} form, for reading over RCON.
     *
     * <h2>Why this is not part of {@code regions}</h2>
     * {@code regions} answers "what shape is the world in" for somebody looking at a server. This
     * answers "did the thing I just did have the effect I predicted", and that needs the pairs: a
     * section count means nothing without how many sections have ever been added and removed, and a
     * migration counter means nothing without the retirement counter that would explain a zero.
     *
     * <h2>Why the format is flat</h2>
     * The numbers that matter here are read as a delta across a single command — force-load a chunk,
     * read, release it, read again. Until now they existed only in the shutdown summary, which is one
     * measurement per boot; three scenarios were abandoned on inference because taking a second
     * reading meant restarting a 451-mod server. Flat {@code key=value} pairs are what a script can
     * subtract without parsing a panel.
     */
    private static int sendPartition(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        StringBuilder sb = new StringBuilder("§6[Tessera] Partition detail§r\n");

        if (!EngineTelemetry.available()) {
            sb.append("§c No engine on this server — this is stock NeoForge. Nothing below exists.§r\n");
            String text = sb.toString();
            source.sendSuccess(() -> Component.literal(text), false);
            return 0;
        }

        for (ServerLevel level : server.getAllLevels()) {
            EngineTelemetry.PartitionDetail partition = EngineTelemetry.partitionDetailOf(level);
            if (partition.regions() == 0 && partition.sectionsAdded() == 0) {
                continue;
            }

            sb.append("§7 ").append(partition.dimension()).append("§r\n");
            sb.append(String.format(Locale.ROOT, "   regions=%d sections=%d largest=%d liveChunks=%d\n",
                    partition.regions(), partition.sections(), partition.largestRegion(), partition.liveChunks()));
            sb.append(String.format(Locale.ROOT, "   sectionsAdded=%d sectionsRemoved=%d adopted=%d\n",
                    partition.sectionsAdded(), partition.sectionsRemoved(), partition.adoptions()));
            // The membership pair. Admissions climbing while releases stay flat is the partition
            // owning ground the world no longer has, which is invisible in every other number here.
            sb.append(String.format(Locale.ROOT, "   chunkAdmissions=%d chunkReleases=%d\n",
                    partition.chunkAdmissions(), partition.chunkReleases()));
            // adopt is the one membership path that does not go through full status, so it is also
            // the one whose admissions nothing can release. Which caller asked, not just how many.
            sb.append(String.format(Locale.ROOT, "   adoptedBy: %s declined=%d\n",
                    partition.adoptionBreakdown(), EngineTelemetry.tickersNotTicking()));
            sb.append(String.format(Locale.ROOT, "   merges=%d splits=%d splitsDeferred=%d defects=%d\n",
                    partition.merges(), partition.splits(), partition.splitsDeferred(), partition.defects()));

            if (partition.sectionsRemoved() == 0 && partition.sectionsAdded() > 0) {
                sb.append("§e   No section has ever left this partition. Nothing can split until one does.§r\n");
            }
            if (partition.splitsDeferred() > 0) {
                sb.append("§e   Splits were deferred for undelivered mail and nothing retries them.§r\n");
            }
            if (partition.defects() > 0) {
                sb.append("§4   The partition is not sound — see the log for each defect.§r\n");
            }

            EngineTelemetry.TrackerIndexDetail index = EngineTelemetry.trackerIndexOf(level);
            if (!index.enabled()) {
                sb.append("§8   index: shadow off (-Dneoforge.tessera.trackerShadow=true)§r\n");
                continue;
            }

            sb.append(String.format(Locale.ROOT,
                    "   index: comparisons=%d outside=%d transitions=%d merged=%d splitMoves=%d "
                            + "retired=%d orphaned=%d seeded=%d\n",
                    index.comparisons(), index.outsidePartition(), index.transitions(), index.merged(),
                    index.splitMoves(), index.retired(), index.orphaned(), index.seeded()));

            if (index.merged() == 0 || index.splitMoves() == 0) {
                sb.append("§e   A migration path has not run yet. Agreement proves nothing about it.§r\n");
            }
        }

        String text = sb.toString();
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    /**
     * Where a region tick's time goes, per phase.
     *
     * <h2>How to read it</h2>
     * The first four phases are <b>CPU time</b>, summed across region threads, so their total may
     * legitimately exceed the wall clock. {@code barrier} and {@code dispatch} are <b>wall time</b> on
     * the server thread. They are printed apart and never added, because one total built from both
     * would look authoritative and mean nothing.
     * <p>
     * {@code parallelism} is the ratio of the two: entity CPU time over barrier wall time, which is
     * how many workers were busy while the server thread waited. One means the work was serial
     * however many threads it ran on.
     *
     * <h2>Why there are two ratios and not one</h2>
     * Because {@code barrier} is not only waiting. It is measured around the call that waits for the
     * workers, and that call also runs chunk tasks on behalf of workers blocked on ground only the
     * server thread can load. A run that pumped heavily therefore reads low for a reason that has
     * nothing to do with dispatch — 0.61 in the first two-player measurement, with 3 831 tasks
     * pumped, and the two things it could have meant needed opposite responses.
     * <p>
     * So the barrier is printed as its parts — work, probing, parked, and the submit/scan/drain
     * left over — and {@code dispatchParallelism} divides by the waiting alone. {@code pumpShare}
     * is what says which of the two readings applies, and the pump's sample count is printed
     * against the pump counter so that a timing nobody can vouch for announces itself.
     * <p>
     * Percentiles are upper bounds of power-of-two bands. The histogram knows a sample is somewhere
     * inside a band and interpolating would invent the remaining digits.
     */
    private static int sendProfile(CommandSourceStack source) {
        if (!EngineTelemetry.available()) {
            source.sendFailure(Component.literal("§c[Tessera] No engine on this server; nothing to profile."));
            return 0;
        }

        List<net.neoforged.neoforge.tessera.tick.RegionTickProfiler.PhaseReport> rows =
                EngineTelemetry.tickProfile();

        StringBuilder sb = new StringBuilder("§6[Tessera] Tick profile§r\n");
        sb.append(String.format(Locale.ROOT, "§8 %-14s %9s %10s %9s %9s %9s %9s\n",
                "phase", "count", "total ms", "mean us", "p50 us", "p95 us", "max us"));

        boolean anything = false;
        for (var row : rows) {
            if (row.count() == 0) {
                sb.append(String.format(Locale.ROOT, "§8 %-14s %9s\n", row.phase(), "never ran"));
                continue;
            }
            anything = true;
            // The median is printed beside the mean because together they separate two explanations
            // the mean alone cannot. Two regions whose entity phases sum to the barrier's wall time
            // either ran sequentially, which would be a defect, or ran in parallel with one of them
            // empty, which is a workload — and both produce an identical mean. A median near zero
            // says the second; a median near half the barrier says the first.
            sb.append(String.format(Locale.ROOT, "§7 %-14s §r%9d %10.1f %9d %9s %9s %9d\n",
                    row.phase(), row.count(), row.totalNanos() / 1.0e6, row.meanMicros(),
                    "<=" + row.medianUpperBoundMicros(), "<=" + row.p95UpperBoundMicros(),
                    row.maxNanos() / 1000L));
        }

        var barrier = EngineTelemetry.tickBarrierBreakdown();
        if (barrier.barrierNanos() > 0) {
            sb.append(String.format(Locale.ROOT,
                    "§7 barrier is:§r %.1f ms work (pump) §8+§r %.1f ms probing §8+§r %.1f ms spinning "
                            + "§8+§r %.1f ms parked §8+§r %.1f ms submit/scan/drain§r\n",
                    barrier.pumpNanos() / 1.0e6, barrier.probeNanos() / 1.0e6,
                    barrier.spinNanos() / 1.0e6, barrier.idleNanos() / 1.0e6,
                    barrier.residualNanos() / 1.0e6));

            // Spin time alone cannot say the spin worked: a barrier that spun a millisecond and then
            // parked fourteen has spent both, and the phase totals would show a healthy spin beside
            // the same old sleep. These two counters are what say it caught the barrier.
            long spun = EngineTelemetry.spinResolvedBarriers();
            long fell = EngineTelemetry.parkFallbackBarriers();
            if (spun + fell > 0) {
                // The budget is printed with the estimate it came from, because a budget on its own
                // cannot be told from a constant — and a constant is what this used to be. One
                // millisecond, calibrated on the clean room, caught 1 barrier of 4 201 on ATM10
                // because its regions are three times heavier.
                sb.append(String.format(Locale.ROOT,
                        "§7 barriers resolved by spinning:§r %d of %d §8(%.0f%%; %d fell back to "
                                + "parking)§r\n",
                        spun, spun + fell, spun * 100.0 / (spun + fell), fell));
                sb.append(String.format(Locale.ROOT,
                        "§7 spin budget:§r %.2f ms §8(from a slowest-region estimate of %.2f ms)§r\n",
                        EngineTelemetry.spinBudgetNanos() / 1.0e6,
                        EngineTelemetry.slowestTaskEstimateNanos() / 1.0e6));
            }

            if (!barrier.consistent()) {
                // The parts came to more than the whole, so a sub-phase was recorded outside the
                // barrier that contains it and every ratio below is describing something else.
                sb.append("§c The parts exceed the barrier. Something records a barrier sub-phase\n");
                sb.append("§c outside the BARRIER timing - the split below is not trustworthy.§r\n");
            }
        }

        // The pump phase and the pump counter are incremented on the same branch, so they must
        // agree. Printed as a pair rather than as one number, because a timing whose sample count
        // nobody checks is exactly how the barrier came to mean two things at once.
        long pumped = EngineTelemetry.pumpedTasksSinceReset();
        long samples = EngineTelemetry.pumpSamples();
        if (pumped != samples) {
            sb.append(String.format(Locale.ROOT,
                    "§c pump timing disagrees with the pump counter: %d samples against %d tasks.\n"
                            + "§c Treat pumpShare and dispatchParallelism as unproven until this is 0.§r\n",
                    samples, pumped));
        }

        // Why the barrier outlasted the work inside it. Printed as two numbers because the two
        // answers need different projects: a large queue wait is the thread scheduler and a
        // spin-before-park would shrink it; a large hidden-work figure is this engine doing things
        // its entity phase never reported, and no amount of scheduler tuning touches that.
        var cost = EngineTelemetry.dispatchCost();
        if (cost.regionTaskNanos() > 0) {
            sb.append(String.format(Locale.ROOT,
                    "§7 queue wait:§r %.1f ms §8(submit -> worker start)§r  "
                            + "§7hidden work:§r %.1f ms §8(regionTask - entities)§r\n",
                    cost.queueWaitNanos() / 1.0e6, cost.hiddenWorkNanos() / 1.0e6));
            sb.append(String.format(Locale.ROOT,
                    "§7 park:§r %d us mean for a 50 us request §8(%dx overshoot, %d parks)§r\n",
                    cost.meanParkMicros(), cost.parkOvershoot(), cost.parkSamples()));
            sb.append(String.format(Locale.ROOT, "§7 verdict:§r %s§r\n", cost.verdict()));
        }

        // Every dispatched task records exactly one queue-wait sample. Fewer samples than tasks
        // would bias the latency downwards by dropping the tasks that waited longest, which is the
        // direction that makes the instrument flatter the worse the problem gets.
        long dispatched = EngineTelemetry.dispatchedTasksSinceReset();
        long queueSamples = EngineTelemetry.queueWaitSamples();
        if (dispatched != queueSamples) {
            sb.append(String.format(Locale.ROOT,
                    "§c queue-wait samples disagree with tasks dispatched: %d against %d.\n"
                            + "§c A task was submitted and never measured; treat the wait as a floor.§r\n",
                    queueSamples, dispatched));
        }

        double parallelism = EngineTelemetry.tickParallelism();
        double dispatch = EngineTelemetry.tickDispatchParallelism();
        double pumpShare = EngineTelemetry.tickPumpShare();

        sb.append(String.format(Locale.ROOT, "§7 parallelism:§r %.2f §8(entity CPU / whole barrier - "
                + "a lower bound, the barrier also works)§r\n", parallelism));
        sb.append(String.format(Locale.ROOT, "§7 dispatchParallelism:§r %.2f §8(entity CPU / barrier "
                + "minus pumping - this is the one to argue from)§r\n", dispatch));
        sb.append(String.format(Locale.ROOT, "§7 pumpShare:§r %.1f%% §8(of barrier wall time spent "
                + "loading chunks for blocked workers, %d tasks)§r\n", pumpShare * 100.0, pumped));

        if (!anything) {
            sb.append("§e Nothing has been profiled yet. No region has ticked, or profiling is off\n");
            sb.append("§e (-Dneoforge.tessera.profile=false).§r\n");
        } else if (dispatch > 0 && dispatch < 1.5 && pumpShare < 0.10) {
            // Both conditions, not just the ratio. A low ratio with a high pump share says the
            // server thread was loading the workers' chunks, which needs the opposite response.
            sb.append("§e Barely above serial, and the barrier was not pumping: the workers really\n");
            sb.append("§e are idle while it holds. Optimising a phase below will not help.§r\n");
        } else if (pumpShare >= 0.10) {
            sb.append(String.format(Locale.ROOT,
                    "§e %.0f%% of the barrier was chunk work for blocked workers, not waiting. A low\n"
                            + "§e parallelism here is the chunk system, not the dispatch.§r\n",
                    pumpShare * 100.0));
        }

        String text = sb.toString();
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int resetProfile(CommandSourceStack source) {
        EngineTelemetry.resetTickProfile();
        source.sendSuccess(() -> Component.literal(
                "§6[Tessera] §7Tick profile cleared — the next reading covers only what happens from now."), false);
        return 1;
    }

    private static int sendCallSites(CommandSourceStack source) {
        StringBuilder sb = new StringBuilder("§6[Tessera] Protected call sites§r\n");
        List<CallSiteVerifier.Finding> findings = CallSiteVerifier.findings();

        for (ProtectedCallSite site : ProtectedCallSite.ALL) {
            List<CallSiteVerifier.Finding> mine = findings.stream()
                    .filter(finding -> finding.site().equals(site))
                    .toList();
            String verdict;
            if (!CallSiteVerifier.verifiedClasses().contains(site.owner())) {
                verdict = "§8not verified§r";
            } else if (mine.isEmpty()) {
                verdict = "§aintact§r";
            } else if (mine.stream().anyMatch(CallSiteVerifier.Finding::fatal)) {
                verdict = "§4MISSING§r";
            } else if (mine.stream().anyMatch(f -> f.kind() == CallSiteVerifier.Kind.BYPASSED)) {
                verdict = "§ebypassed§r";
            } else {
                verdict = "§cdegraded§r";
            }

            sb.append(String.format(Locale.ROOT, "§7 %-28s §8%-22s §r%s\n",
                    site.simpleOwner() + "." + site.methodName(), site.requiredCall(), verdict));
            for (CallSiteVerifier.Finding finding : mine) {
                sb.append("§8    ").append(finding.detail()).append("§r\n");
            }
        }

        if (CallSiteVerifier.verifiedClasses().isEmpty()) {
            sb.append("§e Verification never ran. Either this is not the fork, or the witness mixins\n");
            sb.append("§e did not apply — in both cases nothing above has actually been checked.§r");
        }
        String text = sb.toString();
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int setPolicy(CommandSourceStack source, String requested) {
        if (!EngineTelemetry.available()) {
            source.sendFailure(Component.literal(
                    "§c[Tessera] No engine on this server; there is no policy to set."));
            return 0;
        }

        Tessera.Policy policy;
        try {
            policy = Tessera.Policy.valueOf(requested.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            source.sendFailure(Component.literal(
                    "§c[Tessera] Unknown policy '" + requested + "'. Expected OFF, LOG or STRICT."));
            return 0;
        }

        Tessera.setPolicy(policy);
        source.sendSuccess(() -> Component.literal(
                "§6[Tessera] §7Ownership policy is now §r" + policy.name()
                        + (policy == Tessera.Policy.OFF
                                ? "\n§c Checks are switched off. Violations will not be detected or counted.§r"
                                : "")), true);
        return 1;
    }

    private static int sendEntityStats(CommandSourceStack source, int count) {
        Map<String, Integer> entityCounts = new HashMap<>();
        MinecraftServer server = source.getServer();
        for (ServerLevel level : server.getAllLevels()) {
            for (var entity : level.getAllEntities()) {
                entityCounts.merge(entity.getType().toShortString(), 1, Integer::sum);
            }
        }

        StringBuilder sb = new StringBuilder("§6[Tessera] Top-" + count + " entity types§r\n");
        entityCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(count)
                .forEach(entry -> sb.append(String.format(Locale.ROOT, "§7 %-40s §r%d\n",
                        entry.getKey(), entry.getValue())));

        int total = entityCounts.values().stream().mapToInt(Integer::intValue).sum();
        sb.append("§7Total: §r").append(total).append(" entities");

        String text = sb.toString();
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static String yesNo(boolean value) {
        return value ? "§aYes§r" : "§cNo§r";
    }
}
