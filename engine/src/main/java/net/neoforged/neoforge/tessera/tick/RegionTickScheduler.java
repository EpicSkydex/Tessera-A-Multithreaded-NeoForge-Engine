/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.tick;

import com.mojang.logging.LogUtils;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Runs region ticks on worker threads and does not return until every one of them has finished.
 *
 * <h2>The barrier</h2>
 * This is stage 1: regions tick in parallel <i>within</i> a tick, and the tick does not advance
 * until all of them are done. Everything level-wide — weather, the entity index, the player list —
 * then runs with no region in flight at all.
 * <p>
 * That barrier is not a temporary simplification, it is what makes this stage analysable. Under
 * independent region clocks a mistake in ownership shows up as two regions disagreeing about a
 * shared structure several ticks after the fact; under a barrier the same mistake is confined to
 * one tick, with every participant still on the stack. Independent clocks scale better and come
 * later, once this configuration has been shown to hold.
 *
 * <h2>Why workers are a distinct thread type</h2>
 * Workers are {@link TickThread}s, and only {@code TickThread}s can hold a region claim. A pool of
 * plain threads would be able to run the same code while every ownership check silently passed,
 * because a check can only ask "does the caller own this" of a caller capable of owning anything.
 * Making the pool's threads the credential-bearing type means an ownership violation on a worker is
 * reported for the same reason it would be on the server thread.
 *
 * <h2>Failure policy</h2>
 * A region tick that throws fails the barrier. This deliberately inverts the previous
 * implementation's approach of logging per-entity exceptions and continuing: a race that surfaces
 * as an exception has usually already left a shared structure inconsistent, and continuing turns a
 * diagnosable crash into corruption that reappears somewhere unrelated several ticks later.
 */
public final class RegionTickScheduler {
    private static final Logger LOGGER = LogUtils.getLogger();

    /** System property overriding the worker count, e.g. {@code -Dneoforge.tessera.workers=8}. */
    public static final String WORKERS_PROPERTY = "neoforge.tessera.workers";

    /** System property enabling parallel region ticking. Off unless explicitly switched on. */
    public static final String PARALLEL_PROPERTY = "neoforge.tessera.parallel";

    /**
     * Pins the spin budget in nanoseconds, overriding the adaptive one. {@code 0} disables spinning
     * and restores the pre-spin behaviour exactly, which is what makes an A/B possible on one build.
     * <p>
     * Unset — the normal case — means the budget follows the load. See {@link #spinBudgetNanos()}.
     */
    public static final String SPIN_PROPERTY = "neoforge.tessera.barrierSpinNanos";

    /** {@code null} unless somebody pinned the budget by hand. */
    @Nullable
    private static final Long SPIN_OVERRIDE = Long.getLong(SPIN_PROPERTY);

    /**
     * Below this the budget is not worth shortening: it is about what a thread wake-up plus one poll
     * of the futures costs, and a shorter budget would park on waits it could have caught.
     */
    private static final long SPIN_FLOOR_NANOS = 250_000L;

    /**
     * Above this, parking is right and spinning is waste.
     * <p>
     * A region that takes more than ten milliseconds leaves the server thread with real time to give
     * away, and burning a core through it buys nothing — which is the whole reason the spin is
     * bounded at all. It also caps the damage if the estimate below is ever wrong.
     */
    private static final long SPIN_CEILING_NANOS = 10_000_000L;

    /**
     * Smoothed estimate of the <b>slowest</b> region task in a barrier, in nanoseconds.
     * <p>
     * The slowest and not the average, because a barrier ends when its last region does: two regions
     * of 1 ms and 5 ms average to 3 ms while the barrier waits 5.
     * <p>
     * Weighted at one eighth, which is a shift rather than a division and supplies the hysteresis a
     * threshold needs anyway. An estimate that tracked the last barrier exactly would move the budget
     * every tick and thrash the caches the spin exists to keep warm.
     */
    private static final AtomicLong SLOWEST_TASK = new AtomicLong();

    /** The slowest task in the barrier now in flight, folded into {@link #SLOWEST_TASK} at its end. */
    private static final AtomicLong BARRIER_SLOWEST = new AtomicLong();

    /**
     * How many {@code onSpinWait} hints per pass before re-polling the futures and pumping again.
     * <p>
     * Small on purpose. The spin's whole safety argument is that it returns to the top of the loop
     * often enough to keep servicing the chunk queue; a large burst would turn a bounded spin into a
     * short sleep with the same deadlock as a long one.
     */
    private static final int SPIN_BURST = 64;

    /** Barriers that finished before the spin budget ran out. */
    private static final LongAdder SPIN_RESOLVED = new LongAdder();

    /** Barriers that outlasted the spin budget and parked. */
    private static final LongAdder PARK_FALLBACKS = new LongAdder();

    /** {@return barriers that completed without ever parking} */
    public static long spinResolvedBarriers() {
        return SPIN_RESOLVED.sum();
    }

    /** {@return barriers that spent their spin budget and fell back to parking} */
    public static long parkFallbackBarriers() {
        return PARK_FALLBACKS.sum();
    }

    /**
     * {@return how long to spin before parking, in nanoseconds}
     * <p>
     * Half again the slowest region task recently seen, clamped. <b>A constant does not work here,
     * and one shipped before this did.</b> One millisecond was calibrated on the clean room, where a
     * region task takes 641 us. On ATM10 with 451 mods they take 2 166 us, so the budget expired
     * before the work finished and the barrier parked anyway: <b>1 barrier of 4 201 caught</b>, a
     * millisecond of core burned each time to arrive at the same 8.8 ms sleep. Pinning it to 6 ms
     * took that to 3 702 of 3 783 and {@code parallelism} from 0.52 to 1.85 — and would be just as
     * wrong again for a world whose regions are heavier still.
     * <p>
     * So the number comes from the load rather than from a measurement of one world.
     */
    public static long spinBudgetNanos() {
        if (SPIN_OVERRIDE != null) {
            return SPIN_OVERRIDE;
        }

        long slowest = SLOWEST_TASK.get();
        if (slowest <= 0L) {
            // Nothing measured yet. The floor rather than zero, so the first barriers of a server's
            // life are not the only ones that sleep.
            return SPIN_FLOOR_NANOS;
        }
        return Math.clamp(slowest + slowest / 2L, SPIN_FLOOR_NANOS, SPIN_CEILING_NANOS);
    }

    /** {@return the smoothed slowest-region-task estimate the budget is derived from, in nanos} */
    public static long slowestTaskEstimateNanos() {
        return SLOWEST_TASK.get();
    }

    /**
     * Folds the barrier that just finished into the estimate.
     * <p>
     * Called once per barrier on the server thread, after every worker has returned, so the read of
     * {@link #BARRIER_SLOWEST} sees all of them.
     */
    private static void observeBarrier() {
        long observed = BARRIER_SLOWEST.getAndSet(0L);
        if (observed <= 0L) {
            return;
        }

        long previous = SLOWEST_TASK.get();
        SLOWEST_TASK.set(previous <= 0L ? observed : previous + (observed - previous) / 8L);
    }

    private static final LongAdder PARALLEL_BATCHES = new LongAdder();
    private static final LongAdder PARALLEL_TASKS = new LongAdder();

    /**
     * Chunk-system tasks executed by the server thread while it was holding the barrier.
     * <p>
     * Non-zero means the barrier really did have to work rather than wait — each one is a request a
     * region worker was blocked on, and every one of them would have been a deadlock before.
     * <p>
     * How many is only half the question; the other half is how long, which is
     * {@link RegionTickProfiler.Phase#BARRIER_PUMP}. This counter is that phase's witness: both are
     * incremented on the same branch of the same condition, so the phase's sample count must equal
     * this sum. 3 831 pumped tasks said the barrier was working and could not say whether that was
     * a microsecond of it or all of it.
     */
    private static final LongAdder PUMPED_TASKS = new LongAdder();

    /**
     * What {@link #PUMPED_TASKS} read when the profile was last cleared.
     * <p>
     * Exists because the witness and the thing it witnesses had different lifetimes, and that is a
     * defect this project has now produced five times. {@code BARRIER_PUMP}'s sample count is
     * cleared by {@code /tessera profile reset}; this counter is cumulative since boot, because the
     * monitor wants it that way. Comparing the two directly reported a divergence of 60 133 on a run
     * where nothing whatever was wrong — a false alarm from a check built to catch real ones, which
     * is the failure mode {@code ProtectedCallSite} warns about in its own documentation.
     */
    private static volatile long pumpedAtProfileReset;

    /** {@return chunk tasks the barrier has run for blocked workers since the server started} */
    public static long pumpedTasks() {
        return PUMPED_TASKS.sum();
    }

    /**
     * {@return chunk tasks the barrier has run since the profile was last cleared}
     * <p>
     * The number to compare against {@code BARRIER_PUMP}'s sample count: same branch, and now the
     * same lifetime. A divergence here is a real one.
     */
    public static long pumpedTasksSinceProfileReset() {
        return PUMPED_TASKS.sum() - pumpedAtProfileReset;
    }

    /** What {@link #PARALLEL_TASKS} read when the profile was last cleared. */
    private static volatile long tasksAtProfileReset;

    /**
     * {@return region tasks dispatched to workers since the profile was last cleared}
     * <p>
     * The witness for {@link RegionTickProfiler.Phase#QUEUE_WAIT}: every submitted task increments
     * this and records exactly one queue-wait sample, so the two must agree. Fewer samples than
     * tasks means a task was submitted and never ran — which would not throw, and would quietly
     * shrink the measured latency by dropping precisely the tasks that waited longest.
     * <p>
     * Rebased with the profile rather than compared against the cumulative sum, because doing that
     * the other way round is the defect this file already produced once.
     */
    public static long parallelTasksSinceProfileReset() {
        return PARALLEL_TASKS.sum() - tasksAtProfileReset;
    }

    /** Rebases the since-reset views; called when the profile is cleared. */
    public static void markProfileReset() {
        pumpedAtProfileReset = PUMPED_TASKS.sum();
        tasksAtProfileReset = PARALLEL_TASKS.sum();
    }

    @Nullable
    private static volatile ExecutorService workers;

    private static volatile boolean enabled;

    private static int workerCount;

    private RegionTickScheduler() {}

    public static boolean isEnabled() {
        return enabled;
    }

    public static int workerCount() {
        return workerCount;
    }

    public static long parallelBatches() {
        return PARALLEL_BATCHES.sum();
    }

    public static long parallelTasks() {
        return PARALLEL_TASKS.sum();
    }

    /**
     * Creates the worker pool if parallel ticking is switched on.
     */
    public static void start() {
        if (workers != null) {
            return;
        }

        enabled = Boolean.getBoolean(PARALLEL_PROPERTY);
        if (!enabled) {
            LOGGER.info("[Tessera] Parallel region ticking is off; set -D{}=true to enable it", PARALLEL_PROPERTY);
            return;
        }

        int configured = Integer.getInteger(WORKERS_PROPERTY, 0);
        // One fewer than the available cores by default: the server thread is not idle during a
        // region batch, it participates, so claiming every core would oversubscribe by one.
        workerCount = configured > 0 ? configured : Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            TickThread thread = new TickThread(null, runnable, "tessera-region-" + sequence.incrementAndGet(), true);
            thread.setDaemon(true);
            return thread;
        };

        workers = Executors.newFixedThreadPool(workerCount, factory);
        LOGGER.info("[Tessera] Parallel region ticking enabled with {} worker(s)", workerCount);
    }

    public static void stop() {
        ExecutorService pool = workers;
        if (pool != null) {
            pool.shutdownNow();
            workers = null;
            enabled = false;
            // The estimate describes a world that is going away. Carrying it into the next pool
            // would size the first barriers of a new server against the last ones of an old.
            SLOWEST_TASK.set(0L);
            BARRIER_SLOWEST.set(0L);
        }
    }

    /**
     * Runs every task on a worker and blocks until all have finished — the barrier itself.
     * <p>
     * The calling thread waits rather than participating. It holds a claim of its own, and letting
     * it execute a region task would mean narrowing an already-narrowed claim from the wrong place.
     *
     * @throws RuntimeException if any task failed, after every other task has finished
     */
    public static void runAndAwait(List<? extends Callable<Void>> tasks, java.util.function.BooleanSupplier pump) {
        ExecutorService pool = workers;
        if (pool == null || tasks.isEmpty()) {
            throw new IllegalStateException("no worker pool");
        }

        PARALLEL_BATCHES.increment();
        PARALLEL_TASKS.add(tasks.size());

        // The barrier waits by *working*, not by parking.
        //
        // A worker that reads a chunk its region does not own has no way to answer it itself; the
        // chunk system belongs to the server thread, so vanilla's fallback hands the request over
        // and blocks on the result. If the server thread is parked in invokeAll waiting for that
        // same worker, the two wait for each other and the tick never ends — measured with Create:
        // Aeronautics, whose physics sub-levels put entities on ground no region owns:
        //
        //   worker  getChunk -> supplyAsync(mainThreadProcessor).join()   waiting for the server thread
        //   server  runAndAwait -> invokeAll                              waiting for the worker
        //
        // So while the batch is in flight this thread services the chunk queue. That is the only
        // queue it may touch here: it still holds the level-wide claim, and the work it runs is the
        // work a worker is explicitly blocked on. Parking only happens when there is nothing to do,
        // which is also what keeps this from becoming a spin.
        // Each task is wrapped rather than timed by its author, because the two clocks that matter
        // start on different threads. The stamp is taken here, on the submitting thread, immediately
        // before the task is handed to the pool; it is read on the worker that picks the task up.
        // Wrapping also means any future caller of this method is measured without knowing it.
        //
        // Timing the task from inside its own body - which is what ENTITIES does - cannot see the
        // interval this exists to measure, and that interval was 3 to 8 ms of every barrier with no
        // phase to its name.
        List<Future<Void>> futures = new java.util.ArrayList<>(tasks.size());
        for (Callable<Void> task : tasks) {
            long submittedAt = RegionTickProfiler.begin();
            futures.add(pool.submit(() -> {
                RegionTickProfiler.end(RegionTickProfiler.Phase.QUEUE_WAIT, submittedAt);
                // Taken unconditionally, not through the profiler: the spin budget is derived from
                // this and has to keep working with -Dneoforge.tessera.profile=false. `end` ignores
                // the stamp when profiling is off, so one clock read serves both.
                long startedAt = System.nanoTime();
                try {
                    return task.call();
                } finally {
                    long elapsed = System.nanoTime() - startedAt;
                    RegionTickProfiler.end(RegionTickProfiler.Phase.REGION_TASK, startedAt);
                    BARRIER_SLOWEST.accumulateAndGet(elapsed, Math::max);
                }
            }));
        }

        // Read once, before anything can finish: the budget describes what barriers have been
        // costing lately, not what this one is doing. Changing it mid-wait would make the deadline
        // depend on the very task it is waiting for.
        long spinBudget = spinBudgetNanos();
        long spinDeadline = System.nanoTime() + spinBudget;
        boolean parked = false;

        while (true) {
            boolean pending = false;
            for (int i = 0; i < futures.size(); i++) {
                if (!futures.get(i).isDone()) {
                    pending = true;
                    break;
                }
            }

            if (!pending) {
                break;
            }

            // Timed, and timed on both branches, because the same call means opposite things
            // depending on what it returns. A pump that ran a task is work the server thread had to
            // do for a worker that could not; a pump that found nothing is the cost of asking. Until
            // these were told apart the barrier's wall time was one number containing both, and
            // `parallelism` divided entity work by it without being able to say which.
            long pumpStarted = RegionTickProfiler.begin();
            boolean progressed;
            try {
                progressed = pump.getAsBoolean();
            } catch (Throwable t) {
                // A failing chunk task must not strand the barrier: the workers still have to be
                // drained below, and the failure surfaces there or on the next poll.
                LOGGER.error("[Tessera] Chunk task failed while servicing the region barrier", t);
                progressed = false;
            }

            if (progressed) {
                // Recorded on the same branch as the counter, so PUMPED_TASKS is the witness that
                // this phase timed tasks that ran. If the two ever disagree, the phase is measuring
                // something other than what its name says.
                RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER_PUMP, pumpStarted);
                PUMPED_TASKS.increment();
                continue;
            }

            RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER_PROBE, pumpStarted);

            // Spin first, park later.
            //
            // parkNanos(50_000) does not sleep for 50 us. It sleeps until the host's scheduler gets
            // round to it, which at the Windows default timer resolution is the 15.6 ms quantum —
            // measured at 14 730 us against 641 us of region work, one park per barrier, the server
            // thread waking fourteen milliseconds after the work it waited for had finished.
            //
            // The spin is a short burst that RETURNS TO THE TOP OF THIS LOOP, not a sleep of its
            // own. That is not a detail: the server thread must keep servicing the chunk queue while
            // it waits, or a worker blocked on a foreign chunk read waits for a thread that is busy
            // spinning — the Create: Aeronautics deadlock rebuilt out of new parts. Every iteration
            // re-polls the futures and calls pump() again.
            //
            // And it is bounded. Spinning burns a core, which is worth it for a wait shorter than
            // the clock can express and pure waste when a thousand TNT entities put a region at
            // 40 ms. Past the budget this falls back to parking, which is the previous behaviour.
            if (spinBudget > 0L && System.nanoTime() < spinDeadline) {
                long spinStarted = RegionTickProfiler.begin();
                for (int i = 0; i < SPIN_BURST; i++) {
                    Thread.onSpinWait();
                }
                RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER_SPIN, spinStarted);
            } else {
                parked = true;
                long parkStarted = RegionTickProfiler.begin();
                java.util.concurrent.locks.LockSupport.parkNanos(50_000L);
                RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER_IDLE, parkStarted);
            }
        }

        // The witness that the spin is doing what it was built for. `spinResolved` counts barriers
        // that finished without ever parking; `parkFallbacks` counts those that outlasted the budget
        // and parked anyway. Spin time alone cannot say whether spinning helped — a barrier that
        // spun for a millisecond and then parked for fourteen has spent both, and the phase totals
        // would show a healthy-looking spin next to the same old sleep.
        if (parked) {
            PARK_FALLBACKS.increment();
        } else {
            SPIN_RESOLVED.increment();
        }

        // Every worker has returned, so this read sees all of them. Folded here rather than in the
        // wrapper because the estimate is per barrier — the slowest of a batch, which is what the
        // next barrier will be waiting for.
        observeBarrier();

        // Every future is drained before anything is rethrown. Leaving a task running past the
        // barrier would put a worker inside a region while the level-wide phases run, which is the
        // one thing the barrier exists to prevent.
        Throwable failure = null;
        for (Future<Void> future : futures) {
            try {
                future.get();
            } catch (Exception e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (failure == null) {
                    failure = cause;
                } else {
                    failure.addSuppressed(cause);
                }
            }
        }

        if (failure != null) {
            throw new RuntimeException("Region tick failed", failure);
        }
    }
}
