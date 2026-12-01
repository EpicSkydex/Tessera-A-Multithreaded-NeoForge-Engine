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
import net.neoforged.neoforge.tessera.tick.RegionTickScheduler;
import org.junit.jupiter.api.Test;

/**
 * The barrier must wait by working, not by parking.
 *
 * <h2>The deadlock this reproduces</h2>
 * A region worker that reads a chunk its region does not own cannot answer it itself — the chunk
 * system belongs to the server thread, so vanilla hands the request over and blocks on the result.
 * If the server thread is meanwhile parked waiting for that worker to finish, neither can move:
 *
 * <pre>
 * worker  getChunk -> supplyAsync(mainThreadProcessor).join()   waiting for the server thread
 * server  runAndAwait -> invokeAll                              waiting for the worker
 * </pre>
 *
 * Measured with Create: Aeronautics, whose physics sub-levels put entities on ground no region owns.
 * The tick never ended and the watchdog killed the server after sixty seconds.
 * <p>
 * The shape is reproduced here with a latch standing in for the chunk request: the worker task
 * cannot finish until the pump runs, and the pump only runs if the barrier services it. Against the
 * behaviour that shipped — {@code invokeAll}, which parks — this test does not fail with a wrong
 * value, it hangs, which is why every case carries its own timeout.
 */
public class RegionBarrierPumpTest {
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

    @Test
    void aWorkerBlockedOnTheBarriersOwnQueueStillCompletes() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> withScheduler(() -> {
            CountDownLatch served = new CountDownLatch(1);
            AtomicBoolean workerFinished = new AtomicBoolean();

            List<Callable<Void>> tasks = List.of(() -> {
                // Stands in for getChunk handing a foreign read to the server thread and joining.
                served.await();
                workerFinished.set(true);
                return null;
            });

            AtomicBoolean pumped = new AtomicBoolean();
            RegionTickScheduler.runAndAwait(tasks, () -> {
                if (pumped.compareAndSet(false, true)) {
                    served.countDown();
                    return true;
                }

                return false;
            });

            assertThat(workerFinished).isTrue();
            assertThat(pumped).isTrue();
        }));
    }

    @Test
    void aBatchThatNeedsNoServicingStillReturns() {
        // The ordinary case must not regress into a spin or a stall when the pump never has work.
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> withScheduler(() -> {
            AtomicBoolean ran = new AtomicBoolean();
            RegionTickScheduler.runAndAwait(List.of(() -> {
                ran.set(true);
                return null;
            }), () -> false);

            assertThat(ran).isTrue();
        }));
    }

    @Test
    void aFailingRegionTaskStillFailsTheBarrier() {
        // The failure policy is load-bearing: a race that surfaced as an exception has usually
        // already left something inconsistent, so the barrier must not swallow it while pumping.
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> withScheduler(() -> {
            try {
                RegionTickScheduler.runAndAwait(List.of(() -> {
                    throw new IllegalStateException("region task failed");
                }), () -> false);
                assertThat(false).as("the barrier swallowed a failing region task").isTrue();
            } catch (RuntimeException expected) {
                assertThat(expected).hasRootCauseMessage("region task failed");
            }
        }));
    }
}
