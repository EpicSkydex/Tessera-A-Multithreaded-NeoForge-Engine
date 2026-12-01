/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.neoforged.neoforge.tessera.tick.RegionTickProfiler;
import net.neoforged.neoforge.tessera.tick.RegionTickScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The barrier's wall time, split into the work it did and the waiting it did.
 *
 * <h2>The number this exists to disambiguate</h2>
 * The first two-player run reported {@code parallelism} 0.61 — entity CPU time over barrier wall
 * time, below one, apparently saying that dispatching the work cost more than doing it. It did not
 * say that, because {@code BARRIER} is measured around {@link RegionTickScheduler#runAndAwait} and
 * that call waits <i>and</i> runs chunk tasks for workers blocked on ground only the server thread
 * can load. 3 831 such tasks ran in that measurement. Real work sat in the denominator and in
 * neither numerator, so the ratio was a lower bound on efficiency rather than a measure of waste,
 * and the two things it could have meant — "stop dispatching so much" and "the server thread spent
 * the tick loading the workers' chunks" — call for opposite responses.
 *
 * <h2>What is asserted, and what deliberately is not</h2>
 * That pump time lands in the pump phase and nowhere else, that the parts fit inside the whole, and
 * that the two ratios differ by exactly the pumping. Not the durations themselves: the clock is
 * real, the build machine is shared, and a test that pins nanoseconds gets ignored within a week.
 * Every timing assertion here is an ordering or a band.
 *
 * <h2>Shared state, and why it holds</h2>
 * The profiler's accumulators are static, so every case here resets them first and the class relies
 * on JUnit running test classes sequentially — which it does by default, and which
 * {@code RegionTickProfilerTest} already depends on for the same reason. {@code RegionBarrierPumpTest}
 * drives {@link RegionTickScheduler#runAndAwait} without any {@code BARRIER} timing around it, so its
 * probe and park samples would land here if the two ever ran at once. Enabling parallel execution
 * would not fail this file loudly; it would make a test about the accuracy of a measurement produce
 * inaccurate measurements.
 *
 * <h2>Against the behaviour this replaces</h2>
 * Every case here fails on the code that shipped: it recorded no pump time at all, so
 * {@code barrierPump} was zero while tasks were being pumped, and {@code dispatchParallelism} —
 * which divides by the barrier <i>minus</i> the pumping — was arithmetically identical to
 * {@code parallelism} for every run that ever existed. The final case pins that identity as
 * something that may only hold when nothing was pumped.
 */
public class BarrierPumpAccountingTest {
    /**
     * Long enough that one pumped task is unmistakable against scheduler jitter, short enough that
     * the suite does not notice. The barrier polls with 50 us parks, so a pump of this size is
     * larger than any single park it competes with.
     */
    private static final long PUMP_NANOS = 4_000_000L;

    private static void burn(long nanos) {
        long until = System.nanoTime() + nanos;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    private static void withScheduler(Runnable body) {
        String previous = System.getProperty(RegionTickScheduler.PARALLEL_PROPERTY);
        System.setProperty(RegionTickScheduler.PARALLEL_PROPERTY, "true");
        try {
            RegionTickScheduler.start();
            body.run();
        } finally {
            RegionTickScheduler.stop();
            if (previous == null) {
                System.clearProperty(RegionTickScheduler.PARALLEL_PROPERTY);
            } else {
                System.setProperty(RegionTickScheduler.PARALLEL_PROPERTY, previous);
            }
        }
    }

    /**
     * Runs a barrier whose single task cannot finish until the pump has served it {@code serves}
     * times, with each service burning {@link #PUMP_NANOS}. Times the whole thing as
     * {@code BARRIER}, exactly as {@code RegionTickLoop} does.
     *
     * @return how many times the pump reported having done work
     */
    private static int barrierServedBy(int serves) {
        AtomicInteger pumped = new AtomicInteger();
        CountDownLatch served = new CountDownLatch(serves);
        AtomicBoolean workerFinished = new AtomicBoolean();

        List<Callable<Void>> tasks = List.of(() -> {
            // Stands in for a worker handing a foreign chunk read to the server thread and joining.
            served.await();
            workerFinished.set(true);
            return null;
        });

        long barrier = RegionTickProfiler.begin();
        RegionTickScheduler.runAndAwait(tasks, () -> {
            if (served.getCount() == 0) {
                return false;
            }

            burn(PUMP_NANOS);
            served.countDown();
            pumped.incrementAndGet();
            return true;
        });
        RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER, barrier);

        assertThat(workerFinished).as("the worker never completed, so this measured nothing").isTrue();
        return pumped.get();
    }

    private static long nanosOf(RegionTickProfiler.Phase phase) {
        return RegionTickProfiler.totalNanos(phase);
    }

    @BeforeEach
    void clear() {
        RegionTickProfiler.reset();
    }

    @Test
    @DisplayName("time spent running a blocked worker's chunk task is recorded as work, not as waiting")
    void pumpingIsTimedApartFromWaiting() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            int serves = 3;
            int pumped = barrierServedBy(serves);
            assertThat(pumped).isEqualTo(serves);

            // The load has to exist before the measurement means anything - three runs in this
            // project produced plausible numbers from load that was never there.
            assertThat(nanosOf(RegionTickProfiler.Phase.BARRIER))
                    .as("the barrier itself was never timed")
                    .isPositive();

            assertThat(nanosOf(RegionTickProfiler.Phase.BARRIER_PUMP))
                    .as("%d tasks were pumped and none of their time was recorded", serves)
                    .isGreaterThanOrEqualTo(PUMP_NANOS * serves);
        }));
    }

    @Test
    @DisplayName("the pump phase counts exactly the tasks the pump counter counts")
    void everyPumpSampleIsATaskThatRan() {
        // The pairing that makes the phase mean what its name says. Both are incremented on the
        // same branch, so a divergence is the phase timing something that did no work - which is
        // precisely the confusion the whole split exists to end.
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            long before = RegionTickScheduler.pumpedTasks();
            int serves = 4;
            int pumped = barrierServedBy(serves);

            assertThat(pumped).isEqualTo(serves);
            assertThat(RegionTickScheduler.pumpedTasks() - before)
                    .as("the scheduler's own counter disagrees with the pump")
                    .isEqualTo(serves);
            assertThat(RegionTickProfiler.count(RegionTickProfiler.Phase.BARRIER_PUMP))
                    .as("pump samples must be exactly the pumped tasks, not the pump calls")
                    .isEqualTo(serves);
        }));
    }

    @Test
    @DisplayName("the pump witness survives a profile reset, because it is rebased with it")
    void thePairingHoldsAcrossAProfileReset() {
        // The defect this pins, found in the field within an hour of the pairing being built: the
        // profile reset cleared BARRIER_PUMP's sample count and left the scheduler's cumulative
        // counter alone, so the check compared a since-reset number against a since-boot one and
        // reported 160 585 against 220 718 on a run where the pairing was exact. A false alarm from
        // a detector built to catch real ones costs the detector its credibility the first time,
        // which is the whole argument for it existing.
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            barrierServedBy(3);

            // A measurement scoped to one experiment, taken on a server that has been up a while.
            RegionTickProfiler.reset();
            int serves = 2;
            barrierServedBy(serves);

            assertThat(RegionTickScheduler.pumpedTasksSinceProfileReset())
                    .as("the witness still counts pumps from before the reset")
                    .isEqualTo(serves);
            assertThat(RegionTickProfiler.count(RegionTickProfiler.Phase.BARRIER_PUMP))
                    .isEqualTo(serves);
            assertThat(RegionTickScheduler.pumpedTasks())
                    .as("the cumulative counter must NOT be reset - the monitor reads it since boot")
                    .isGreaterThanOrEqualTo(serves + 3);
        }));
    }

    @Test
    @DisplayName("a pump that finds nothing is probing, and is not counted as work")
    void anEmptyPumpIsNotWork() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            AtomicBoolean ran = new AtomicBoolean();
            CountDownLatch release = new CountDownLatch(1);

            long barrier = RegionTickProfiler.begin();
            List<Callable<Void>> tasks = List.of(() -> {
                release.await();
                ran.set(true);
                return null;
            });

            AtomicInteger probes = new AtomicInteger();
            RegionTickScheduler.runAndAwait(tasks, () -> {
                // Let the barrier probe a few times with nothing to do, then let the worker go.
                if (probes.incrementAndGet() >= 3) {
                    release.countDown();
                }
                return false;
            });
            RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER, barrier);

            assertThat(ran).isTrue();
            assertThat(nanosOf(RegionTickProfiler.Phase.BARRIER_PUMP))
                    .as("nothing was ever pumped, so no time may be attributed to pumping")
                    .isZero();
            assertThat(RegionTickProfiler.count(RegionTickProfiler.Phase.BARRIER_PROBE))
                    .as("the probes were not recorded, so they would hide in the residual")
                    .isGreaterThanOrEqualTo(probes.get());

            // Spinning or parked, but recorded either way. This used to assert parking specifically,
            // which encoded the behaviour rather than the requirement: since the barrier spins
            // before it parks, a short wait like this one now never reaches the park at all. The
            // requirement was always that time spent waiting is attributed to a phase and not left
            // in the residual.
            assertThat(nanosOf(RegionTickProfiler.Phase.BARRIER_IDLE)
                    + nanosOf(RegionTickProfiler.Phase.BARRIER_SPIN))
                            .as("the barrier waited and none of that wait was recorded as spin or park")
                            .isPositive();
        }));
    }

    @Test
    @DisplayName("the parts of the barrier fit inside the barrier")
    void theBreakdownAddsUp() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            barrierServedBy(3);

            RegionTickProfiler.BarrierBreakdown breakdown = RegionTickProfiler.barrierBreakdown();

            // A negative residual means a sub-phase was recorded outside the barrier meant to
            // contain it, and every number derived from the split would be describing something
            // else. It is reported rather than clamped for that reason.
            assertThat(breakdown.consistent())
                    .as("parts exceed the whole: pump %d + probe %d + idle %d > barrier %d",
                            breakdown.pumpNanos(), breakdown.probeNanos(),
                            breakdown.idleNanos(), breakdown.barrierNanos())
                    .isTrue();
            assertThat(breakdown.pumpNanos() + breakdown.probeNanos()
                    + breakdown.idleNanos() + breakdown.residualNanos())
                            .isEqualTo(breakdown.barrierNanos());
        }));
    }

    @Test
    @DisplayName("dispatch parallelism divides by the waiting only, so pumping raises it above parallelism")
    void dispatchParallelismExcludesThePumping() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            barrierServedBy(3);

            // Entity work, as a worker would record it. Its size does not matter; what matters is
            // that both ratios are computed from the same numerator.
            RegionTickProfiler.end(RegionTickProfiler.Phase.ENTITIES, System.nanoTime() - 2_000_000L);

            double parallelism = RegionTickProfiler.parallelism();
            double dispatch = RegionTickProfiler.dispatchParallelism();

            // The whole point of the instrument. On the code this replaces these two were the same
            // arithmetic and 0.61 could not be told from 0.61.
            assertThat(dispatch)
                    .as("dispatch parallelism must exclude the pumped work from its denominator")
                    .isGreaterThan(parallelism);
            assertThat(RegionTickProfiler.pumpShare())
                    .as("three pumped tasks of %d ns are not a rounding error in this barrier", PUMP_NANOS)
                    .isGreaterThan(0.10);
        }));
    }

    @Test
    @DisplayName("with nothing pumped the two ratios agree, which is what makes their difference readable")
    void withoutPumpingTheRatiosAreIdentical() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            AtomicBoolean ran = new AtomicBoolean();

            long barrier = RegionTickProfiler.begin();
            RegionTickScheduler.runAndAwait(List.of(() -> {
                burn(2_000_000L);
                ran.set(true);
                return null;
            }), () -> false);
            RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER, barrier);

            assertThat(ran).isTrue();
            RegionTickProfiler.end(RegionTickProfiler.Phase.ENTITIES, System.nanoTime() - 2_000_000L);

            assertThat(RegionTickProfiler.pumpShare()).isZero();
            // Equal, not merely close: with a zero pump total the two expressions are the same
            // division. If they ever differ here, the split has started subtracting something else.
            assertThat(RegionTickProfiler.dispatchParallelism())
                    .isEqualTo(RegionTickProfiler.parallelism());
        }));
    }
}
