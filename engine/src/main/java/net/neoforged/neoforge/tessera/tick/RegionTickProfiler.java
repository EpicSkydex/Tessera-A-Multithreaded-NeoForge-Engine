/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.tick;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Where a region tick's time actually goes.
 *
 * <h2>Why this exists before any optimisation does</h2>
 * Every optimisation proposed for this engine so far has been an argument rather than a measurement,
 * and several of them turned out to be aimed at code Mojang had already fixed — collision iteration
 * that no longer boxes, chunk saving that is already asynchronous, an entity index that is already a
 * primitive spatial hash. Arguing about which of them is worth doing is cheaper than doing them and
 * still more expensive than knowing.
 * <p>
 * So this answers one question and nothing else: <b>of the time a region spends ticking, how much
 * goes where.</b> Until that is on the screen, "async pathfinding would help" and "the inbox is a
 * bottleneck" are both unfalsifiable, and this project's whole method is that a counter has to be
 * able to say no.
 *
 * <h2>Wall time and CPU time are not the same number here</h2>
 * Region phases run on several threads at once. Summing {@link Phase#ENTITIES} across regions gives
 * <b>CPU time</b>, which legitimately exceeds the wall clock; {@link Phase#BARRIER} is <b>wall
 * time</b> on the server thread waiting for those workers. They are reported apart and never added
 * together, because a single "total" built from both would be meaningless in exactly the way that is
 * hard to notice.
 * <p>
 * The ratio between them is the most useful thing here: entity CPU time divided by barrier wall time
 * is how many workers were actually busy while the server thread waited. One means the parallelism is
 * doing nothing.
 *
 * <h2>The barrier is not one number, and reading it as one was wrong</h2>
 * The first two-player run reported {@code parallelism} 0.61 and it was not usable, because
 * {@link Phase#BARRIER} is measured around {@code RegionTickScheduler.runAndAwait} and that call
 * <b>waits and works</b>: while the batch is in flight the server thread services chunk requests
 * that region workers are blocked on — 3 831 of them in that run, generation included. Real work
 * therefore sat in the ratio's denominator and never in its numerator, which makes 0.61 a lower
 * bound on efficiency rather than a measure of waste.
 * <p>
 * The two readings it could have been demanded opposite responses. "The barrier costs more than it
 * dispatches" says dispatch less; "the server thread did the workers' chunk loading" says leave
 * dispatch alone and look at the chunk system. {@link Phase#BARRIER_PUMP},
 * {@link Phase#BARRIER_PROBE} and {@link Phase#BARRIER_IDLE} split the total into work, the cost of
 * asking for work, and waiting, so that {@link #dispatchParallelism()} can divide by the waiting
 * alone and {@link #pumpShare()} can say which reading applies. What is left over after the three —
 * {@link BarrierBreakdown#residualNanos()} — is submitting and draining the futures, and it is
 * reported rather than folded into the waiting, because a remainder nobody names is where the next
 * ambiguous number comes from.
 *
 * <h2>What it costs</h2>
 * Two {@code System.nanoTime()} calls per phase per region per tick — bounded by the number of
 * regions, not by the number of entities or blocks. At nine regions that is under a hundred
 * nanosecond reads in a fifty-millisecond budget. Accumulation is into a thread-local {@code long[]}
 * with no allocation and no contention; the arrays are merged only when somebody asks for a report.
 * <p>
 * Off with {@code -Dneoforge.tessera.profile=false} for a run where even that is unwanted.
 */
public final class RegionTickProfiler {
    /** The phases worth telling apart. Adding one costs an array slot and nothing else. */
    public enum Phase {
        /** Entity ticking for one region, on whichever thread holds its claim. CPU time. */
        ENTITIES("entities"),
        /** Block-entity ticking for one region. CPU time. */
        BLOCK_ENTITIES("blockEntities"),
        /** Grouped per-chunk work — scheduled ticks, block events. CPU time. */
        CHUNK_WORK("chunkWork"),
        /** Draining one region's inbox, inside whichever phase took its claim. CPU time. */
        INBOX_DRAIN("inboxDrain"),
        /**
         * A thread blocked waiting for a chunk to load. Wall time, on whichever thread blocked.
         * <p>
         * Split out because the cost of blocking lands in whatever phase the thread happened to be
         * in, which made it look like several unrelated problems. Standing still, the block-entity
         * phase peaked at 1.7 ms; flying, at 135 ms — with the same block entities. What changed was
         * chunk loading, and 229 863 chunk tasks pumped by the barrier on behalf of blocked workers
         * said so from a different direction.
         */
        CHUNK_WAIT("chunkWait"),
        /**
         * The server thread inside the barrier, waiting and working both. Wall time.
         * <p>
         * <b>This phase is not a measure of waiting.</b> It is measured around
         * {@code RegionTickScheduler.runAndAwait}, and that call does two things: it waits for the
         * workers, and it runs chunk tasks on behalf of workers blocked on ground the server thread
         * owns. {@link #BARRIER_PUMP} is the second of those, split out of this total, because
         * without the split "the barrier costs more than it dispatches" and "the server thread did
         * the workers' chunk loading" are the same number and they need opposite responses.
         */
        BARRIER("barrier"),
        /**
         * Chunk work the server thread performed inside the barrier for a blocked worker. Wall time,
         * and a subset of {@link #BARRIER}.
         * <p>
         * This is work, not waiting. It is time the server thread would have had to spend anyway —
         * the request came from a region worker that cannot answer it itself — so counting it as
         * barrier overhead understates the engine and counting it as parallel work overstates it.
         * Its sample count must equal {@code RegionTickScheduler.pumpedTasks()}: both are
         * incremented on the same branch, and a divergence means this phase is timing something
         * other than a task that ran.
         */
        BARRIER_PUMP("barrierPump"),
        /**
         * The server thread asking the chunk queue for work inside the barrier and being told there
         * is none. Wall time, and a subset of {@link #BARRIER}.
         * <p>
         * Separated from {@link #BARRIER_PUMP} because the two are the same call with opposite
         * meanings, and from {@link #BARRIER_IDLE} because a probe that turns out to be expensive
         * would otherwise be indistinguishable from time spent parked. It costs nothing to record —
         * it shares its start stamp with the pump.
         */
        BARRIER_PROBE("barrierProbe"),
        /**
         * The server thread parked inside the barrier with nothing to do. Wall time, and a subset of
         * {@link #BARRIER}.
         * <p>
         * <b>This is the honest denominator for parallelism.</b> Entity CPU time divided by this,
         * rather than by {@link #BARRIER}, is what the dispatch actually cost.
         */
        BARRIER_IDLE("barrierIdle"),
        /**
         * The server thread spinning inside the barrier rather than parking. Wall time, and a subset
         * of {@link #BARRIER}.
         * <p>
         * Burns a core on purpose. {@code LockSupport.parkNanos(50_000)} does not return after 50 us;
         * it returns after the host's scheduling quantum, measured at 1 704, 11 359 and 14 730 us in
         * three runs of identical load. With 641 us of region work per barrier that meant the server
         * thread slept through work that had already finished, for 30 % of a tick budget, on an empty
         * world.
         * <p>
         * Spinning is bounded and then abandoned — see {@code RegionTickScheduler.SPIN_PROPERTY}.
         * Under real load the workers take longer than any sane spin budget and parking is correct;
         * the spin exists for the case where the wait is shorter than the clock can express.
         */
        BARRIER_SPIN("barrierSpin"),
        /**
         * From {@code pool.submit()} until a worker actually begins the task. Wall time, recorded on
         * the worker.
         * <p>
         * <b>This is not a part of {@link #BARRIER} and must never be added to its breakdown.</b> It
         * runs on a worker and overlaps the server thread's parked time rather than dividing it;
         * there are also as many samples per barrier as there are regions, against the barrier's one.
         * It explains where barrier wall time goes without being a summand of it.
         * <p>
         * It exists because barrier wall time exceeded the mean region's entity phase by 3 to 8 ms
         * and that gap was in neither the residual nor the pump. The cause was visible in
         * {@code runParallel}: the {@link #ENTITIES} clock starts <i>inside</i> the submitted task,
         * so everything between submitting and a worker picking it up sat inside the barrier and
         * inside no phase at all. The same disease as the barrier itself, one level down.
         */
        QUEUE_WAIT("queueWait"),
        /**
         * One region task end to end on its worker, from the moment it starts to the moment it
         * returns. Wall time. Strictly contains {@link #ENTITIES}.
         * <p>
         * The discriminating measurement. {@code regionTask} minus {@code entities} is work the task
         * does that the entity phase never saw — taking the claim, draining the inbox, iterating the
         * buckets. Read beside {@link #QUEUE_WAIT} it settles what the gap could not on its own: a
         * large {@code queueWait} is the thread scheduler, and a large {@code regionTask − entities}
         * is work this engine does and does not count.
         */
        REGION_TASK("regionTask"),
        /** The whole entity pass as the server thread sees it, barrier included. Wall time. */
        DISPATCH("dispatch");

        private final String label;

        Phase(String label) {
            this.label = label;
        }

        public String label() {
            return this.label;
        }
    }

    public static final String PROPERTY = "neoforge.tessera.profile";

    private static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty(PROPERTY));

    /**
     * Power-of-two microsecond buckets, so a distribution costs one shift to record.
     * <p>
     * Twenty-four of them reach from a microsecond to about eight seconds, which covers everything
     * from a phase that does nothing to one that has hung. Percentiles read off these are accurate to
     * a factor of two and are reported as ranges for that reason — a percentile printed to three
     * digits from a log histogram is a number pretending to a precision it does not have.
     */
    private static final int BUCKETS = 24;

    private static final int COUNT = 0;
    private static final int TOTAL = 1;
    private static final int MAX = 2;
    private static final int HISTOGRAM = 3;
    private static final int SLOTS = HISTOGRAM + BUCKETS;

    /**
     * Every thread's own accumulator, kept so a report can merge them.
     * <p>
     * Copy-on-write because it is written once per thread that ever ticks a region — a handful of
     * times in a server's life — and read whenever somebody asks for the panel.
     */
    private static final List<long[][]> ALL = new CopyOnWriteArrayList<>();

    private static final ThreadLocal<long[][]> LOCAL = ThreadLocal.withInitial(() -> {
        long[][] mine = new long[Phase.values().length][SLOTS];
        ALL.add(mine);
        return mine;
    });

    private RegionTickProfiler() {}

    public static boolean enabled() {
        return ENABLED;
    }

    /** {@return a start stamp for {@link #end}, or zero when profiling is off} */
    public static long begin() {
        return ENABLED ? System.nanoTime() : 0L;
    }

    /**
     * Records how long a phase took.
     *
     * @param startedAt what {@link #begin()} returned; zero is ignored, so a caller never has to
     *                  branch on whether profiling is on
     */
    public static void end(Phase phase, long startedAt) {
        if (!ENABLED || startedAt == 0L) {
            return;
        }

        long elapsed = System.nanoTime() - startedAt;
        if (elapsed < 0) {
            return;
        }

        long[] slot = LOCAL.get()[phase.ordinal()];
        slot[COUNT]++;
        slot[TOTAL] += elapsed;
        if (elapsed > slot[MAX]) {
            slot[MAX] = elapsed;
        }

        long micros = elapsed / 1_000L;
        int bucket = micros <= 0 ? 0 : 63 - Long.numberOfLeadingZeros(micros);
        slot[HISTOGRAM + Math.min(bucket, BUCKETS - 1)]++;
    }

    // --- reading ---------------------------------------------------------------------------------

    /** One phase, merged across every thread that recorded it. */
    public record PhaseReport(
            String phase,
            long count,
            long totalNanos,
            long maxNanos,
            long medianUpperBoundMicros,
            long p95UpperBoundMicros) {
        /** {@return the mean, in microseconds; zero when the phase never ran} */
        public long meanMicros() {
            return this.count == 0 ? 0 : this.totalNanos / this.count / 1_000L;
        }
    }

    /** {@return one row per phase, in declaration order, merged across threads} */
    public static List<PhaseReport> report() {
        List<PhaseReport> rows = new java.util.ArrayList<>(Phase.values().length);

        for (Phase phase : Phase.values()) {
            long count = 0;
            long total = 0;
            long max = 0;
            long[] histogram = new long[BUCKETS];

            for (long[][] perThread : ALL) {
                long[] slot = perThread[phase.ordinal()];
                count += slot[COUNT];
                total += slot[TOTAL];
                max = Math.max(max, slot[MAX]);
                for (int i = 0; i < BUCKETS; i++) {
                    histogram[i] += slot[HISTOGRAM + i];
                }
            }

            rows.add(new PhaseReport(
                    phase.label(), count, total, max,
                    percentile(histogram, count, 50), percentile(histogram, count, 95)));
        }

        return rows;
    }

    /**
     * {@return the upper bound of the bucket the requested percentile falls in, in microseconds}
     * <p>
     * An upper bound rather than an interpolated value. The histogram knows the sample is somewhere
     * inside a power-of-two band and interpolating would invent the rest.
     */
    private static long percentile(long[] histogram, long count, int percent) {
        if (count == 0) {
            return 0;
        }

        long target = count * percent / 100;
        long seen = 0;
        for (int i = 0; i < BUCKETS; i++) {
            seen += histogram[i];
            if (seen >= target) {
                return 1L << (i + 1);
            }
        }
        return 1L << BUCKETS;
    }

    /** {@return the summed nanoseconds recorded against one phase, across every thread} */
    public static long totalNanos(Phase phase) {
        long total = 0;
        for (long[][] perThread : ALL) {
            total += perThread[phase.ordinal()][TOTAL];
        }
        return total;
    }

    /** {@return how many samples one phase recorded, across every thread} */
    public static long count(Phase phase) {
        long count = 0;
        for (long[][] perThread : ALL) {
            count += perThread[phase.ordinal()][COUNT];
        }
        return count;
    }

    /**
     * {@return workers busy per unit of barrier wall time, or 0 when the barrier never ran}
     * <p>
     * Entity CPU time divided by the wall time the server thread spent inside the barrier. One means
     * the work was effectively serial however many threads it was spread over; the worker count is
     * the ceiling.
     * <p>
     * <b>This is a lower bound, not a verdict.</b> Its denominator is the whole barrier, which
     * contains chunk work the server thread did for blocked workers as well as time it spent
     * waiting — so a run that pumped heavily reads low for a reason that has nothing to do with
     * dispatch. It is kept unchanged because it is the number published in the handover;
     * {@link #dispatchParallelism()} is the one to argue from, and {@link #pumpShare()} is what says
     * how far apart they are.
     */
    public static double parallelism() {
        long barrier = totalNanos(Phase.BARRIER);
        return barrier == 0 ? 0.0 : (double) totalNanos(Phase.ENTITIES) / (double) barrier;
    }

    /**
     * {@return entity CPU time over the barrier wall time that was <i>not</i> chunk work, or 0 when
     * the barrier never ran}
     * <p>
     * The same ratio as {@link #parallelism()} with the pumping taken out of the denominator, which
     * makes it a statement about dispatch alone: how much entity work the workers got through per
     * unit of time the server thread gave up to wait for them. Below one here — with a pump share
     * near zero to confirm there was nothing else in the barrier — means dispatching the work
     * genuinely cost more than doing it would have.
     * <p>
     * When nothing was pumped this is exactly {@link #parallelism()}. That equality is the check
     * that the split is wired up: the two readings may only differ by pump time.
     */
    public static double dispatchParallelism() {
        long waited = totalNanos(Phase.BARRIER) - totalNanos(Phase.BARRIER_PUMP);
        return waited <= 0 ? 0.0 : (double) totalNanos(Phase.ENTITIES) / (double) waited;
    }

    /**
     * {@return the fraction of barrier wall time spent running chunk tasks for blocked workers}
     * <p>
     * The number that decides which of two opposite readings a low {@link #parallelism()} is. Near
     * zero, the barrier really was idle and the dispatch is not paying for itself. Substantial, and
     * the barrier was working — the ratio was low because its denominator contained the workers'
     * chunk loading, and the response is to look at the chunk system rather than at dispatch.
     */
    public static double pumpShare() {
        long barrier = totalNanos(Phase.BARRIER);
        return barrier == 0 ? 0.0 : (double) totalNanos(Phase.BARRIER_PUMP) / (double) barrier;
    }

    /**
     * What the barrier's wall time was actually made of.
     *
     * @param barrierNanos  the whole phase, as measured around {@code runAndAwait}
     * @param pumpNanos     chunk tasks run for blocked workers — work
     * @param probeNanos    asking the chunk queue and finding nothing — overhead of pumping
     * @param idleNanos     parked with nothing to do — waiting
     * @param residualNanos what is left: submitting the tasks, scanning the futures, draining them
     */
    public record BarrierBreakdown(
            long barrierNanos,
            long pumpNanos,
            long probeNanos,
            long idleNanos,
            long spinNanos,
            long residualNanos) {
        /**
         * {@return whether the parts fit inside the whole}
         * <p>
         * False means a sub-phase was recorded outside the barrier that is supposed to contain it —
         * {@code runAndAwait} reached from a path with no {@code BARRIER} timing around it, say.
         * A breakdown that does not add up is reporting on something other than the barrier, and it
         * says so rather than presenting a negative remainder as a small one.
         */
        public boolean consistent() {
            return this.residualNanos >= 0;
        }
    }

    /**
     * Why a barrier took longer than the work inside it.
     *
     * @param queueWaitNanos  submitting a region task to a worker starting it — the thread scheduler
     * @param regionTaskNanos region tasks end to end on their workers
     * @param entitiesNanos   the entity phase inside those tasks
     * @param hiddenWorkNanos {@code regionTask − entities}: work the task does and the entity phase
     *                        never saw — the claim, the inbox drain, the bucket walk
     */
    public record DispatchCost(
            long queueWaitNanos,
            long regionTaskNanos,
            long entitiesNanos,
            long hiddenWorkNanos,
            long barrierIdleNanos,
            long parkSamples) {
        /** {@return the mean time one {@code parkNanos} call actually took, in microseconds} */
        public long meanParkMicros() {
            return this.parkSamples == 0 ? 0 : this.barrierIdleNanos / this.parkSamples / 1_000L;
        }

        /**
         * {@return how many times longer a park lasted than the 50 us it asked for}
         * <p>
         * On a host whose timer resolution is the Windows default this reaches the 15.6 ms
         * scheduling quantum, and the barrier becomes one oversized sleep regardless of how little
         * work it is waiting for.
         */
        public long parkOvershoot() {
            return this.meanParkMicros() / 50L;
        }

        /**
         * {@return which explanation the numbers support, in one line}
         * <p>
         * <b>It must be able to answer "neither".</b> The first version of this compared the two
         * candidates only against each other and always crowned one, so it reported "thread
         * scheduling" on a run where queue wait was 155 ms and hidden work 2.2 ms — against a
         * barrier of 34 149 ms that neither of them came close to explaining. A detector obliged to
         * pick a winner will pick one from a field of losers, which is worse than silence because it
         * reads exactly like an answer.
         */
        public String verdict() {
            if (this.regionTaskNanos == 0) {
                return "nothing dispatched — no verdict";
            }

            // Does either candidate account for a meaningful share of what the barrier gave up?
            long unexplained = this.barrierIdleNanos - this.queueWaitNanos - this.hiddenWorkNanos;
            if (this.barrierIdleNanos > 0 && unexplained > this.barrierIdleNanos / 2) {
                return String.format(Locale.ROOT,
                        "NEITHER — queue wait and hidden work together explain %d%% of the parked time. "
                                + "A 50 us park took %d us on average (%dx). The barrier is sleeping "
                                + "through work that is already finished.",
                        100 - (unexplained * 100 / this.barrierIdleNanos),
                        this.meanParkMicros(), this.parkOvershoot());
            }
            if (this.queueWaitNanos > this.hiddenWorkNanos * 2) {
                return "thread scheduling: workers are slow to start, not slow to run";
            }
            if (this.hiddenWorkNanos > this.queueWaitNanos * 2) {
                return "hidden work: the region task does more than its entity phase reports";
            }
            return "both, comparably — neither explanation dominates";
        }
    }

    /** {@return the queue latency and the unreported work inside a region task, side by side} */
    public static DispatchCost dispatchCost() {
        long regionTask = totalNanos(Phase.REGION_TASK);
        long entities = totalNanos(Phase.ENTITIES);
        return new DispatchCost(
                totalNanos(Phase.QUEUE_WAIT),
                regionTask,
                entities,
                Math.max(0L, regionTask - entities),
                totalNanos(Phase.BARRIER_IDLE),
                count(Phase.BARRIER_IDLE));
    }

    /**
     * {@return the barrier's wall time split into work, probing, waiting and what is left}
     * <p>
     * {@link Phase#QUEUE_WAIT} and {@link Phase#REGION_TASK} are deliberately absent. They are wall
     * time on workers, concurrent with the server thread's parked time rather than carved out of it,
     * and adding either would make the parts exceed the whole — which {@link
     * BarrierBreakdown#consistent()} would then report as a defect that is not there.
     */
    public static BarrierBreakdown barrierBreakdown() {
        long barrier = totalNanos(Phase.BARRIER);
        long pump = totalNanos(Phase.BARRIER_PUMP);
        long probe = totalNanos(Phase.BARRIER_PROBE);
        long idle = totalNanos(Phase.BARRIER_IDLE);
        long spin = totalNanos(Phase.BARRIER_SPIN);
        return new BarrierBreakdown(barrier, pump, probe, idle, spin, barrier - pump - probe - idle - spin);
    }

    /**
     * Wipes every accumulator, so a measurement can be scoped to one experiment.
     * <p>
     * The scheduler's pump counter is rebased at the same instant. It is cumulative since boot
     * because the monitor wants it that way, while {@link Phase#BARRIER_PUMP}'s sample count is
     * cleared here — and a witness on a different clock from the thing it witnesses reports
     * divergences that are its own. That is what happened the first time this ran: 160 585 samples
     * against 220 718 tasks, on a run where the pairing was in fact exact.
     */
    public static void reset() {
        for (long[][] perThread : ALL) {
            for (long[] slot : perThread) {
                java.util.Arrays.fill(slot, 0L);
            }
        }

        RegionTickScheduler.markProfileReset();
    }

    /** {@return a one-line summary per phase, for the log} */
    public static String summary() {
        StringBuilder sb = new StringBuilder();
        for (PhaseReport row : report()) {
            if (row.count() == 0) {
                continue;
            }
            sb.append(String.format(Locale.ROOT, "%s=%dx/%.1fms(mean %dus, p95 <=%dus, max %dus) ",
                    row.phase(), row.count(), row.totalNanos() / 1e6, row.meanMicros(),
                    row.p95UpperBoundMicros(), row.maxNanos() / 1_000L));
        }
        BarrierBreakdown barrier = barrierBreakdown();
        sb.append(String.format(Locale.ROOT,
                "parallelism=%.2f dispatchParallelism=%.2f pumpShare=%.1f%% barrierResidual=%.1fms%s",
                parallelism(), dispatchParallelism(), pumpShare() * 100.0,
                barrier.residualNanos() / 1e6,
                barrier.consistent() ? "" : " (INCONSISTENT: parts exceed the barrier)"));
        return sb.toString();
    }
}
