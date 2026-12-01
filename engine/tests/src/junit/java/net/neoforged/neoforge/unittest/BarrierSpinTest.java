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
import java.util.concurrent.atomic.AtomicInteger;
import net.neoforged.neoforge.tessera.tick.RegionTickProfiler;
import net.neoforged.neoforge.tessera.tick.RegionTickScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The barrier spins for a short wait instead of sleeping through it.
 *
 * <h2>The fourteen milliseconds</h2>
 * {@code LockSupport.parkNanos(50_000)} does not return after 50 us. It returns when the host's
 * scheduler gets round to it, which at the Windows default timer resolution is the 15.6 ms quantum.
 * Measured in the clean room against 641 us of region work: <b>one park per barrier, 14 730 us
 * each</b> — the server thread waking fourteen milliseconds after the work it was waiting for had
 * finished, on an empty world, for thirty per cent of a tick budget.
 * <p>
 * Three runs of identical load measured 1 704, 11 359 and 14 730 us, because timer resolution on
 * Windows is global state that other processes raise and drop. That variance is why every
 * {@code parallelism} figure this project ever published moved without the engine changing.
 *
 * <h2>Two things the spin must not become</h2>
 * <b>It must keep pumping.</b> The server thread services the chunk queue for workers blocked on
 * ground only it can load. A spin that holds the thread without pumping rebuilds the Create:
 * Aeronautics deadlock out of new parts, so the spin is a short burst that returns to the top of the
 * barrier loop rather than a wait of its own.
 * <p>
 * <b>It must give up.</b> Spinning burns a core. That is a good trade for a wait shorter than the
 * clock can express and pure waste when a region is at 40 ms, so past the budget the barrier parks
 * exactly as it did before.
 *
 * <h2>Against the behaviour this replaces</h2>
 * Every case fails on the previous code: it parked on the first poll of every barrier, so nothing
 * ever resolved by spinning and the park samples were never zero.
 */
public class BarrierSpinTest {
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

    @BeforeEach
    void clear() {
        RegionTickProfiler.reset();
    }

    @Test
    @DisplayName("a barrier shorter than the spin budget never parks")
    void aShortBarrierIsCaughtByTheSpin() {
        // 400 us of work: the shape of every light tick in the clean room, and the shape that used
        // to cost 14.7 ms of sleep.
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            // One barrier to teach the budget what this load costs. A fresh pool has no estimate and
            // starts at the floor, so its *first* barrier can park — and only its first, because the
            // estimate takes the observed value directly rather than easing towards it from zero.
            // Asserting on a cold pool would be asserting that a measurement exists before anything
            // has been measured.
            //
            // The warm-up burns far longer than the barrier under test, and that asymmetry is the
            // point. The budget is derived from how long the *work* took; the barrier it has to
            // cover is that work plus getting a worker onto a core. When both burned 400 us the
            // whole margin was the 1.5x factor — 200 us — and on a loaded host the worker's wake-up
            // ate it: this test failed once in five runs for a reason that had nothing to do with
            // the spin. Teaching the budget 6 ms and then measuring a 400 us barrier leaves
            // milliseconds of headroom, so what is asserted is the spin-or-park decision rather than
            // the host's scheduler.
            RegionTickScheduler.runAndAwait(List.<Callable<Void>>of(() -> {
                burn(6_000_000L);
                return null;
            }), () -> false);

            long resolvedBefore = RegionTickScheduler.spinResolvedBarriers();
            long fellBefore = RegionTickScheduler.parkFallbackBarriers();
            RegionTickProfiler.reset();

            RegionTickScheduler.runAndAwait(List.<Callable<Void>>of(() -> {
                burn(400_000L);
                return null;
            }), () -> false);

            assertThat(RegionTickScheduler.spinResolvedBarriers() - resolvedBefore)
                    .as("the barrier finished inside the budget and must be recorded as spun")
                    .isEqualTo(1);
            assertThat(RegionTickScheduler.parkFallbackBarriers() - fellBefore)
                    .as("a 400 us wait must not reach the park")
                    .isZero();
            assertThat(RegionTickProfiler.count(RegionTickProfiler.Phase.BARRIER_IDLE))
                    .as("parking at all here is sleeping through work that had already finished")
                    .isZero();
            assertThat(RegionTickProfiler.totalNanos(RegionTickProfiler.Phase.BARRIER_SPIN))
                    .as("the spin must be timed, or it hides inside the residual")
                    .isPositive();
        }));
    }

    @Test
    @DisplayName("a barrier longer than the budget gives up and parks")
    void aLongBarrierFallsBackToParking() {
        // The other half of the trade. Spinning through a 40 ms region would burn a core for nothing;
        // past the budget the old behaviour is the right behaviour.
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            long fellBefore = RegionTickScheduler.parkFallbackBarriers();

            RegionTickScheduler.runAndAwait(List.<Callable<Void>>of(() -> {
                burn(40_000_000L);
                return null;
            }), () -> false);

            assertThat(RegionTickScheduler.parkFallbackBarriers() - fellBefore)
                    .as("a 40 ms barrier must abandon the spin rather than burn a core through it")
                    .isEqualTo(1);
            assertThat(RegionTickProfiler.count(RegionTickProfiler.Phase.BARRIER_IDLE))
                    .as("past the budget the barrier parks, exactly as it used to")
                    .isPositive();
            assertThat(RegionTickProfiler.totalNanos(RegionTickProfiler.Phase.BARRIER_SPIN))
                    .as("it should still have spent its budget spinning first")
                    .isPositive();
        }));
    }

    @Test
    @DisplayName("the spin keeps pumping, so a worker blocked on the barrier's own queue still finishes")
    void theSpinDoesNotStopServicingTheChunkQueue() {
        // The deadlock guard, restated against the new loop. The worker cannot finish until the pump
        // runs, and the pump only runs if the spinning thread returns to the top of the loop. If the
        // spin ever becomes a wait of its own this does not fail with a wrong number — it hangs.
        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> withScheduler(() -> {
            java.util.concurrent.CountDownLatch served = new java.util.concurrent.CountDownLatch(1);
            AtomicInteger pumps = new AtomicInteger();

            RegionTickScheduler.runAndAwait(List.<Callable<Void>>of(() -> {
                served.await();
                return null;
            }), () -> {
                // Only releases the worker once the spinning thread has come back round several
                // times, which it can only do if the spin is a burst rather than a sleep.
                if (pumps.incrementAndGet() >= 5) {
                    served.countDown();
                    return true;
                }
                return false;
            });

            assertThat(pumps.get())
                    .as("the spin stopped pumping and the worker was released by something else")
                    .isGreaterThanOrEqualTo(5);
        }));
    }

    @Test
    @DisplayName("every barrier is counted as either spun or parked, so the ratio means something")
    void thePairingCoversEveryBarrier() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            long before = RegionTickScheduler.spinResolvedBarriers()
                    + RegionTickScheduler.parkFallbackBarriers();

            for (int i = 0; i < 5; i++) {
                RegionTickScheduler.runAndAwait(List.<Callable<Void>>of(() -> null), () -> false);
            }

            long after = RegionTickScheduler.spinResolvedBarriers()
                    + RegionTickScheduler.parkFallbackBarriers();

            // Exactly one of the two per barrier. A barrier counted in neither would make the
            // percentage on the panel a fraction of an unknown, which reads like a measurement.
            assertThat(after - before)
                    .as("five barriers ran and the two counters must account for five")
                    .isEqualTo(5);
        }));
    }

    @Test
    @DisplayName("the breakdown still adds up with a fifth part in it")
    void spinTimeIsAPartOfTheBarrierAndNotAResidual() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            long barrier = RegionTickProfiler.begin();
            RegionTickScheduler.runAndAwait(List.<Callable<Void>>of(() -> {
                burn(400_000L);
                return null;
            }), () -> false);
            RegionTickProfiler.end(RegionTickProfiler.Phase.BARRIER, barrier);

            RegionTickProfiler.BarrierBreakdown breakdown = RegionTickProfiler.barrierBreakdown();

            assertThat(breakdown.spinNanos())
                    .as("spin time left in the residual would report dispatch overhead that is not there")
                    .isPositive();
            assertThat(breakdown.consistent()).isTrue();
            assertThat(breakdown.pumpNanos() + breakdown.probeNanos() + breakdown.idleNanos()
                    + breakdown.spinNanos() + breakdown.residualNanos())
                            .isEqualTo(breakdown.barrierNanos());
        }));
    }
}
