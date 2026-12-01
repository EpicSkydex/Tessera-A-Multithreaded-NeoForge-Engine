/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.junit.jupiter.api.Test;

/**
 * When the chunk executor's queue may be drained under a narrowed claim.
 *
 * <h2>The bug this pins down</h2>
 * {@code MainThreadExecutor.pollTask} refuses the queue whenever a narrowed claim is held, so that
 * level-wide block mutations cannot run under a claim that does not cover them. That is right for a
 * caller draining the queue opportunistically inside a region tick.
 * <p>
 * It deadlocks the server for the other caller. {@code managedBlock} drains the queue because it
 * cannot proceed until a future completes, and that future completes by running a task <i>in that
 * queue</i>. Refusing there parks the thread forever waiting for work it is itself refusing to do.
 * Measured with zero mods on a fresh world: a vault block entity called {@code setChanged}, which
 * reached a neighbouring unloaded chunk, and the watchdog killed the server sixty seconds later. It
 * never showed up under the modpack because C2ME loads chunks on its own threads.
 * <p>
 * The distinction is therefore not who is asking but whether the asker is blocked on the answer.
 * Each case below fails against the behaviour that produced the hang.
 */
public class GlobalTaskDrainTest {
    private static boolean onTickThread(Region region, java.util.function.BooleanSupplier body) {
        AtomicBoolean result = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread thread = new TickThread(() -> {
            TickThread.enterRegion(region);
            try {
                result.set(body.getAsBoolean());
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                TickThread.exitRegion();
            }
        }, "global-task-drain-test");

        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }

        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }

        return result.get();
    }

    private static Region sectioned() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addChunk(0, 0);
        Region region = regionizer.regionAt(RegionSections.fromChunk(0, 0));
        assertThat(region).isNotNull();
        return region;
    }

    @Test
    void anOpportunisticDrainUnderANarrowedClaimIsStillRefused() {
        // The case the guard was written for, and it must keep working: a region tick that reaches
        // the queue on its own initiative runs level-wide block mutations it does not own.
        assertThat(onTickThread(sectioned(), Tessera::mayRunGlobalTasks)).isFalse();
    }

    @Test
    void aBlockingWaitUnderANarrowedClaimMayDrain() {
        assertThat(onTickThread(sectioned(), () -> {
            Tessera.enterChunkWait();
            try {
                return Tessera.mayRunGlobalTasks();
            } finally {
                Tessera.exitChunkWait();
            }
        })).isTrue();
    }

    @Test
    void theWaitScopeIsNestedAndDoesNotLeak() {
        // managedBlock can reenter — a task run inside the drain can itself request a chunk. The
        // scope has to survive that and still close, or the exception outlives the wait and the
        // guard is off for the rest of the tick.
        assertThat(onTickThread(sectioned(), () -> {
            Tessera.enterChunkWait();
            Tessera.enterChunkWait();
            Tessera.exitChunkWait();
            boolean stillPermittedAtDepthOne = Tessera.mayRunGlobalTasks();
            Tessera.exitChunkWait();
            return stillPermittedAtDepthOne && !Tessera.mayRunGlobalTasks();
        })).isTrue();
    }

    @Test
    void aLevelWideClaimNeverNeededTheExceptionAnyway() {
        assertThat(onTickThread(Region.forLevel(Level.OVERWORLD), Tessera::mayRunGlobalTasks)).isTrue();
    }
}
