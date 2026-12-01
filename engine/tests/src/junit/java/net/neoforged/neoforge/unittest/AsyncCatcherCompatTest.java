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
 * The predicate that other mods' thread assertions are widened by.
 *
 * <h2>Why this test exists rather than a server run</h2>
 * The compat shims live outside this repository, in the companion mod, and they cannot be exercised
 * without the modpack. One of them can barely be exercised <i>with</i> it: across four full modpack
 * runs, {@code ChunkMap.removeEntity} was never once reached from a region worker, so the shim that
 * keeps C2ME's catcher from throwing has a measured firing count of zero. The server no longer
 * crashes, but "the crash stopped happening" and "the fix works" are different claims, and only one
 * of them was demonstrated.
 * <p>
 * That is exactly the situation this project's method exists for: assert the property directly,
 * and check the assertion is capable of failing. The counter-check here is the assertion C2ME
 * actually makes — {@code isSameThread()}, which is false on every thread in this test. Each case
 * below that expects {@code true} therefore fails against the unwidened behaviour, and each case
 * that expects {@code false} is a case where the widening must <i>not</i> apply.
 */
public class AsyncCatcherCompatTest {
    /**
     * Runs {@code body} on a real {@link TickThread}, optionally holding {@code region}. The claim
     * is carried by the thread's type, so a test cannot fake holding one any more than a mod can.
     */
    private static boolean onTickThread(Region region, java.util.function.BooleanSupplier body) {
        AtomicBoolean result = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread thread = new TickThread(() -> {
            if (region != null) {
                TickThread.enterRegion(region);
            }

            try {
                result.set(body.getAsBoolean());
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                if (region != null) {
                    TickThread.exitRegion();
                }
            }
        }, "async-catcher-compat-test");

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

    @Test
    void aThreadThatIsNotATickThreadIsNeverVouchedFor() {
        // The case the assertion exists to catch, and the one the widening must leave intact: a
        // netty handler or a mod's own pool has no claim and cannot acquire one.
        assertThat(Tessera.vouchesForAsyncAccess()).isFalse();
    }

    @Test
    void aTickThreadHoldingNoClaimIsNotVouchedFor() {
        // Being the right *type* of thread is not the credential — holding a region is. A pooled
        // worker between region tasks is in exactly this state, and it may not touch world state.
        assertThat(onTickThread(null, Tessera::vouchesForAsyncAccess)).isFalse();
    }

    @Test
    void aTickThreadHoldingALevelWideClaimIsVouchedFor() {
        assertThat(onTickThread(Region.forLevel(Level.OVERWORLD), Tessera::vouchesForAsyncAccess)).isTrue();
    }

    @Test
    void aTickThreadHoldingASectionedClaimIsVouchedFor() {
        // The case that produced the original crash: a worker holding one region's sections, ticking
        // an entity that despawns. Vanilla's own question — "are you the server thread" — answers no
        // here, which is why the assertion had to be widened rather than merely relaxed.
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addChunk(0, 0);
        Region region = regionizer.regionAt(RegionSections.fromChunk(0, 0));

        assertThat(region).isNotNull();
        assertThat(onTickThread(region, Tessera::vouchesForAsyncAccess)).isTrue();
    }

    @Test
    void theGlobalClaimVouchesForAnything() {
        assertThat(onTickThread(Region.global(), Tessera::vouchesForAsyncAccess)).isTrue();
    }

    @Test
    void aChunkShortcutIsReclaimedOnlyForGroundTheCallerOwns() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addChunk(0, 0);
        Region region = regionizer.regionAt(RegionSections.fromChunk(0, 0));
        assertThat(region).isNotNull();

        // Owned ground: the engine's fast path must be allowed to answer, so the other mod's
        // shortcut stands aside.
        assertThat(onTickThread(region, () -> Tessera.claimsChunk(Level.OVERWORLD, 0, 0))).isTrue();

        // Ground far outside this region: not ours to answer for, so the shortcut is left alone and
        // the read stays the other mod's business.
        long far = RegionSections.fromChunk(4096, 4096);
        assertThat(region.covers(Level.OVERWORLD, far)).isFalse();
        assertThat(onTickThread(region, () -> Tessera.claimsChunk(Level.OVERWORLD, 4096, 4096))).isFalse();

        // And a thread with no claim at all never reclaims anything.
        assertThat(Tessera.claimsChunk(Level.OVERWORLD, 0, 0)).isFalse();
    }
}
