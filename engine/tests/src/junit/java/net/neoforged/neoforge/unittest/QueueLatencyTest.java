/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import net.neoforged.neoforge.tessera.tick.RegionTickProfiler;
import net.neoforged.neoforge.tessera.tick.RegionTickScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The interval between submitting a region task and a worker starting it.
 *
 * <h2>The 3 to 8 ms nobody could name</h2>
 * With the barrier split into work, probing, waiting and a named residual, its wall time still
 * exceeded the mean region's entity phase by 3 to 8 ms at every load level measured, and that excess
 * was in none of the four. The cause was in {@code runParallel}: the {@code ENTITIES} clock is
 * started <i>inside</i> the submitted task, so it cannot see anything before a worker picks the task
 * up. Everything between {@code pool.submit()} and that moment was inside the barrier and inside no
 * phase — the same defect as the barrier itself, one level down.
 * <p>
 * Two explanations remained and they call for different work. If the interval is the thread
 * scheduler, it is worker wake-up and a spin-before-park would shrink it. If instead the region task
 * simply does more than its entity phase reports, the interval is real engine work and the answer is
 * to find it. {@code QUEUE_WAIT} and {@code REGION_TASK} tell those apart: the first is the
 * scheduler, and {@code REGION_TASK − ENTITIES} is the work.
 *
 * <h2>The latency is forced, not hoped for</h2>
 * A pool with more workers than tasks starts them immediately and would measure a queue wait near
 * zero — a green test proving nothing, on a machine with twenty-three cores. So these cases run with
 * a single worker and submit two tasks, which makes the second one's wait a property of the
 * arrangement rather than of the build machine's load.
 *
 * <h2>Against the behaviour this replaces</h2>
 * Every case fails on the code that shipped: no phase covered the interval, so {@code queueWait} was
 * zero however long a task waited, and {@code regionTask} did not exist at all.
 */
public class QueueLatencyTest {
    /** Long enough to dominate scheduler jitter by an order of magnitude. */
    private static final long BLOCK_NANOS = 60_000_000L;

    private static void burn(long nanos) {
        long until = System.nanoTime() + nanos;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    /**
     * Runs {@code body} against a pool of exactly {@code workers} threads.
     * <p>
     * The worker count is a property read at {@code start()}, so it has to be set before the pool is
     * created and restored afterwards — a leaked override would silently reconfigure every later
     * test in the module.
     */
    private static void withWorkers(int workers, Runnable body) {
        String previousParallel = System.getProperty(RegionTickScheduler.PARALLEL_PROPERTY);
        String previousWorkers = System.getProperty(RegionTickScheduler.WORKERS_PROPERTY);
        System.setProperty(RegionTickScheduler.PARALLEL_PROPERTY, "true");
        System.setProperty(RegionTickScheduler.WORKERS_PROPERTY, Integer.toString(workers));
        try {
            RegionTickScheduler.start();
            assertThat(RegionTickScheduler.workerCount())
                    .as("the pool did not take the requested worker count, so this measures nothing")
                    .isEqualTo(workers);
            body.run();
        } finally {
            RegionTickScheduler.stop();
            restore(RegionTickScheduler.PARALLEL_PROPERTY, previousParallel);
            restore(RegionTickScheduler.WORKERS_PROPERTY, previousWorkers);
        }
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    @BeforeEach
    void clear() {
        RegionTickProfiler.reset();
    }

    @Test
    @DisplayName("a task queued behind another records the time it spent waiting to start")
    void queueWaitCoversTheIntervalBeforeAWorkerStarts() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withWorkers(1, () -> {
            CountDownLatch running = new CountDownLatch(1);

            List<Callable<Void>> tasks = new ArrayList<>();
            // Occupies the only worker for a known time.
            tasks.add(() -> {
                running.countDown();
                burn(BLOCK_NANOS);
                return null;
            });
            // Cannot start until the first finishes, so its wait is at least BLOCK_NANOS.
            tasks.add(() -> null);

            RegionTickScheduler.runAndAwait(tasks, () -> false);

            assertThat(running.getCount()).as("the blocking task never ran").isZero();
            assertThat(RegionTickProfiler.count(RegionTickProfiler.Phase.QUEUE_WAIT))
                    .as("both submitted tasks must record a queue wait")
                    .isEqualTo(2);
            assertThat(RegionTickProfiler.totalNanos(RegionTickProfiler.Phase.QUEUE_WAIT))
                    .as("the second task waited out the first and none of it was recorded")
                    .isGreaterThanOrEqualTo(BLOCK_NANOS);
        }));
    }

    @Test
    @DisplayName("every task that was submitted is a task that was measured")
    void theSampleCountMatchesTheTaskCount() {
        // The pairing. A task submitted and never started records no sample and would shrink the
        // measured latency by dropping exactly the tasks that waited longest - a bias that makes the
        // instrument read better the worse the thing it measures gets.
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withWorkers(2, () -> {
            AtomicInteger ran = new AtomicInteger();
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                tasks.add(() -> {
                    ran.incrementAndGet();
                    return null;
                });
            }

            RegionTickScheduler.runAndAwait(tasks, () -> false);

            assertThat(ran.get()).isEqualTo(6);
            assertThat(RegionTickScheduler.parallelTasksSinceProfileReset()).isEqualTo(6);
            assertThat(RegionTickProfiler.count(RegionTickProfiler.Phase.QUEUE_WAIT))
                    .as("queue-wait samples must equal the tasks dispatched since the reset")
                    .isEqualTo(RegionTickScheduler.parallelTasksSinceProfileReset());
            assertThat(RegionTickProfiler.count(RegionTickProfiler.Phase.REGION_TASK))
                    .isEqualTo(6);
        }));
    }

    @Test
    @DisplayName("the region task contains its entity phase, so their difference is unreported work")
    void regionTaskContainsTheEntityPhase() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withWorkers(2, () -> {
            RegionTickScheduler.runAndAwait(List.of(() -> {
                // Work outside the entity phase, exactly as taking the claim and draining the inbox
                // are: inside the task, invisible to ENTITIES.
                burn(BLOCK_NANOS / 2);
                RegionTickProfiler.end(
                        RegionTickProfiler.Phase.ENTITIES, System.nanoTime() - BLOCK_NANOS / 4);
                return null;
            }), () -> false);

            RegionTickProfiler.DispatchCost cost = RegionTickProfiler.dispatchCost();

            assertThat(cost.regionTaskNanos())
                    .as("the task must be timed end to end, not from inside its entity phase")
                    .isGreaterThanOrEqualTo(BLOCK_NANOS / 2);
            assertThat(cost.hiddenWorkNanos())
                    .as("half the task was spent outside the entity phase and went unreported")
                    .isPositive();
            assertThat(cost.verdict()).isNotBlank();
        }));
    }

    @Test
    @DisplayName("the verdict says NEITHER when neither candidate explains the parked time")
    void theVerdictCanRefuseToCrownAWinner() {
        // The defect this pins, and it shipped for twenty minutes: the verdict compared queue wait
        // against hidden work and always named one of them, so it reported "thread scheduling" on a
        // field run where the two together were 0.5 % of the barrier. Both had lost and it crowned
        // the less-bad loser, which reads exactly like an answer.
        RegionTickProfiler.reset();

        // A little queue wait, a little hidden work, and an enormous parked time that neither of
        // them accounts for - the shape of the run that exposed this.
        RegionTickProfiler.end(RegionTickProfiler.Phase.QUEUE_WAIT, System.nanoTime() - 150_000L);
        RegionTickProfiler.end(RegionTickProfiler.Phase.REGION_TASK, System.nanoTime() - 200_000L);
        RegionTickProfiler.end(RegionTickProfiler.Phase.ENTITIES, System.nanoTime() - 198_000L);
        RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER_IDLE, System.nanoTime() - 40_000_000L);

        RegionTickProfiler.DispatchCost cost = RegionTickProfiler.dispatchCost();

        assertThat(cost.verdict())
                .as("both candidates are noise against the parked time and the verdict named one")
                .startsWith("NEITHER");
        assertThat(cost.parkOvershoot())
                .as("a 50 us park that took 40 ms is an 800x overshoot and must be reported")
                .isGreaterThan(100L);
    }

    @Test
    @DisplayName("the barrier breakdown stays consistent however long tasks sat in the queue")
    void queueWaitIsNotASummandOfTheBarrier() {
        // QUEUE_WAIT and REGION_TASK are wall time on workers, concurrent with the server thread's
        // parked time rather than carved out of it. Counting either as part of the barrier would
        // make the parts exceed the whole and turn consistent() into a false alarm - which is the
        // same mistake, in the same file, that the pump witness already made once.
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withWorkers(1, () -> {
            List<Callable<Void>> tasks = new ArrayList<>();
            tasks.add(() -> {
                burn(BLOCK_NANOS);
                return null;
            });
            tasks.add(() -> null);

            long barrier = RegionTickProfiler.begin();
            RegionTickScheduler.runAndAwait(tasks, () -> false);
            RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER, barrier);

            assertThat(RegionTickProfiler.totalNanos(RegionTickProfiler.Phase.QUEUE_WAIT))
                    .as("without a real queue wait this case proves nothing")
                    .isGreaterThanOrEqualTo(BLOCK_NANOS);

            RegionTickProfiler.BarrierBreakdown breakdown = RegionTickProfiler.barrierBreakdown();
            assertThat(breakdown.consistent())
                    .as("a large queue wait must not make the barrier's parts exceed its whole")
                    .isTrue();
        }));
    }
}
