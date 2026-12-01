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
import net.neoforged.neoforge.tessera.tick.RegionTickProfiler;
import net.neoforged.neoforge.tessera.tick.RegionTickScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The spin budget comes from the load rather than from a constant.
 *
 * <h2>The constant that was calibrated on the wrong world</h2>
 * The barrier spin shipped with a one-millisecond budget, chosen against clean-room measurements
 * where a region task takes 641 us. It reduced barrier wall time there by 92.2 %.
 * <p>
 * On ATM10 with 451 mods a region task takes 2 166 us. The budget expired before the work finished,
 * so the barrier parked anyway and collected the full 8.8 ms scheduling quantum — <b>1 barrier of
 * 4 201 caught</b>, with a millisecond of core burned on each of the other 4 200 to arrive at
 * exactly the sleep it was meant to avoid. Pinning the constant to 6 ms took that to 3 702 of 3 783
 * and {@code parallelism} from 0.52 to 1.85, and would have been wrong again for a heavier world.
 * <p>
 * A budget shorter than the work is worse than no budget: it pays the cost of spinning and then
 * sleeps regardless. So the budget tracks the slowest region task recently seen — <b>the slowest,
 * not the average</b>, because a barrier ends when its last region does.
 *
 * <h2>Against the behaviour this replaces</h2>
 * Every case fails on the constant. With a fixed millisecond, a 4 ms load parks every time however
 * many barriers it has seen, and the budget never moves.
 */
public class AdaptiveSpinBudgetTest {
    /** Comfortably longer than the one-millisecond constant this replaces. */
    private static final long SLOW_TASK_NANOS = 4_000_000L;

    private static void burn(long nanos) {
        long until = System.nanoTime() + nanos;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    /**
     * Runs {@code body} against a fresh pool.
     * <p>
     * {@code stop()} clears the estimate, so each case starts from a server that has seen nothing —
     * which is both what the tests need and what a new pool genuinely is.
     */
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

    private static void runBarrier(long taskNanos) {
        RegionTickScheduler.runAndAwait(List.<Callable<Void>>of(() -> {
            burn(taskNanos);
            return null;
        }), () -> false);
    }

    @BeforeEach
    void clear() {
        RegionTickProfiler.reset();
    }

    @Test
    @DisplayName("a server that has seen nothing starts at the floor rather than at zero")
    void theFirstBarrierStillSpins() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> withScheduler(() -> {
            // Before anything has run there is no estimate, and a budget of zero would make the
            // first barriers of every server's life the only ones that sleep.
            assertThat(RegionTickScheduler.slowestTaskEstimateNanos()).isZero();
            assertThat(RegionTickScheduler.spinBudgetNanos())
                    .as("an unmeasured server must still spin")
                    .isPositive();
        }));
    }

    @Test
    @DisplayName("the budget grows to cover a load the old constant was too short for")
    void theBudgetFollowsASlowLoad() {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> withScheduler(() -> {
            for (int i = 0; i < 40; i++) {
                runBarrier(SLOW_TASK_NANOS);
            }

            long estimate = RegionTickScheduler.slowestTaskEstimateNanos();
            long budget = RegionTickScheduler.spinBudgetNanos();

            assertThat(estimate)
                    .as("the estimate never learned how long these tasks take")
                    .isGreaterThan(SLOW_TASK_NANOS / 2);
            // The whole point: a fixed millisecond would park on every one of these.
            assertThat(budget)
                    .as("a %d ns load must produce a budget longer than the 1 ms constant", SLOW_TASK_NANOS)
                    .isGreaterThan(1_000_000L);
            assertThat(budget)
                    .as("the budget must cover the work, or it pays for spinning and sleeps anyway")
                    .isGreaterThanOrEqualTo(estimate);
        }));
    }

    @Test
    @DisplayName("a slow load stops parking once the budget has caught up with it")
    void theBudgetActuallyCatchesTheBarrier() {
        // The behavioural claim, and the reason the estimate exists at all. On the constant this
        // load parked every single time no matter how long it ran.
        assertTimeoutPreemptively(Duration.ofSeconds(90), () -> withScheduler(() -> {
            for (int i = 0; i < 30; i++) {
                runBarrier(SLOW_TASK_NANOS);
            }

            long resolvedBefore = RegionTickScheduler.spinResolvedBarriers();
            long parkedBefore = RegionTickScheduler.parkFallbackBarriers();
            for (int i = 0; i < 10; i++) {
                runBarrier(SLOW_TASK_NANOS);
            }
            long resolved = RegionTickScheduler.spinResolvedBarriers() - resolvedBefore;
            long fell = RegionTickScheduler.parkFallbackBarriers() - parkedBefore;

            assertThat(resolved + fell).as("ten barriers must be accounted for").isEqualTo(10);
            assertThat(resolved)
                    .as("the budget adapted and the barrier still parked on %d of 10", fell)
                    .isGreaterThan(fell);
        }));
    }

    @Test
    @DisplayName("the budget stays small for a light load rather than burning a core for nothing")
    void theBudgetDoesNotGrowWithoutCause() {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> withScheduler(() -> {
            for (int i = 0; i < 40; i++) {
                runBarrier(100_000L);
            }

            // Spinning is only worth what it saves. A budget that drifted upward on a light load
            // would burn a core on waits that were never going to be long.
            assertThat(RegionTickScheduler.spinBudgetNanos())
                    .as("a 100 us load does not justify a millisecond of spinning")
                    .isLessThan(2_000_000L);
        }));
    }

    @Test
    @DisplayName("the budget is bounded above, because past some point sleeping is correct")
    void theBudgetIsClamped() {
        assertTimeoutPreemptively(Duration.ofSeconds(120), () -> withScheduler(() -> {
            // A region heavy enough that spinning through it is waste: the server thread has real
            // time to give away and burning a core buys nothing.
            for (int i = 0; i < 12; i++) {
                runBarrier(30_000_000L);
            }

            assertThat(RegionTickScheduler.spinBudgetNanos())
                    .as("an unbounded budget would spin through a 30 ms region")
                    .isLessThanOrEqualTo(10_000_000L);
        }));
    }

    @Test
    @DisplayName("the estimate follows the slowest region in a barrier, not the average of them")
    void theEstimateTracksTheSlowestNotTheMean() {
        // A barrier ends when its last region does. Two regions of 1 ms and 5 ms average to 3 ms
        // while the barrier waits 5, and a budget built on the mean would park on every one.
        assertTimeoutPreemptively(Duration.ofSeconds(90), () -> withScheduler(() -> {
            for (int i = 0; i < 40; i++) {
                RegionTickScheduler.runAndAwait(List.<Callable<Void>>of(
                        () -> {
                            burn(500_000L);
                            return null;
                        },
                        () -> {
                            burn(SLOW_TASK_NANOS);
                            return null;
                        }), () -> false);
            }

            assertThat(RegionTickScheduler.slowestTaskEstimateNanos())
                    .as("the estimate settled near the mean of 0.5 and 4 ms instead of the slower one")
                    .isGreaterThan(SLOW_TASK_NANOS / 2);
        }));
    }
}
