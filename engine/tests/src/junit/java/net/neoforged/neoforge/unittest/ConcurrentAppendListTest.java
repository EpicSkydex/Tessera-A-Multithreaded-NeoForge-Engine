/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.state.ConcurrentAppendList;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.junit.jupiter.api.Test;

/**
 * Covers the pending block-entity-ticker fix: the list that receives the appends, the predicate that
 * decides when to use it, and the field shape that mods' injections depend on.
 */
public class ConcurrentAppendListTest {
    /**
     * The property the whole change rests on. A plain {@code ArrayList} loses appends here — two
     * threads reading the same size, writing the same slot, one write vanishing — and the symptom
     * is a block entity that simply never ticks again, which no crash report will ever point at.
     */
    @Test
    void concurrentAppendsAllArrive() throws InterruptedException {
        List<String> list = new ConcurrentAppendList<>();
        int threads = 8;
        int perThread = 5000;

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            final int id = t;
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        list.add(id + ":" + i);
                    }
                } catch (Throwable throwable) {
                    failure.compareAndSet(null, throwable);
                } finally {
                    done.countDown();
                }
            }, "appender-" + t);
            thread.start();
        }

        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).as("all appenders finished").isTrue();
        assertThat(failure.get()).isNull();

        assertThat(list).hasSize(threads * perThread);
        assertThat(new java.util.HashSet<>(list)).as("no element lost or duplicated").hasSize(threads * perThread);
    }

    /**
     * The drain the level-wide phase performs, in the exact shape vanilla writes it.
     */
    @Test
    void drainsThroughAddAllAndClear() {
        List<String> pending = new ConcurrentAppendList<>();
        List<String> target = new ArrayList<>();

        assertThat(pending.isEmpty()).isTrue();
        pending.add("a");
        pending.add("b");
        assertThat(pending.isEmpty()).isFalse();

        target.addAll(pending);
        pending.clear();

        assertThat(target).containsExactly("a", "b");
        assertThat(pending).isEmpty();
        assertThat(pending.isEmpty()).isTrue();
    }

    @Test
    void behavesAsAListForOrdinaryReads() {
        List<String> list = new ConcurrentAppendList<>();
        list.add("first");
        list.add("second");

        assertThat(list.get(0)).isEqualTo("first");
        assertThat(list.get(1)).isEqualTo("second");
        assertThat(list.contains("second")).isTrue();
        assertThat(list.toArray()).containsExactly("first", "second");
        assertThat(list.stream().toList()).containsExactly("first", "second");
        assertThat(list.remove("first")).isTrue();
        assertThat(list).containsExactly("second");
    }

    /**
     * Not a behaviour test — a compatibility test.
     * <p>
     * Vanilla's {@code addBlockEntityTicker} compiles its ternary to an
     * {@code INVOKEINTERFACE java/util/List.add}. Lithium and friends attach redirects to exactly
     * that instruction, and an injection that finds no target is a hard crash at class load rather
     * than a degraded feature. Widening the field to {@code Collection}, or narrowing it to a queue
     * type, would change the instruction's owner without changing a single line that looks wrong.
     * This asserts the shape so that a future refactor has to argue with a test instead of with a
     * modpack.
     */
    @Test
    void pendingTickerFieldKeepsItsDeclaredType() throws NoSuchFieldException {
        Field field = Level.class.getDeclaredField("pendingBlockEntityTickers");
        assertThat(field.getType()).as("declared type feeding the List.add instruction").isEqualTo(List.class);
    }

    // -- the predicate that routes appends -------------------------------------------------------

    /**
     * A thread inside a region is one of several running at this instant and must defer. A thread
     * holding a whole level, or holding nothing at all, is alone and keeps vanilla's behaviour.
     */
    @Test
    void narrowedClaimIsRecognisedOnlyInsideARegion() throws Exception {
        assertThat(Tessera.holdsNarrowedClaim()).as("a plain thread holds nothing").isFalse();

        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addSection(net.neoforged.neoforge.tessera.region.RegionSections.asLong(0, 0));
        Region sectioned = regionizer.regionAt(net.neoforged.neoforge.tessera.region.RegionSections.asLong(0, 0));

        assertThat(onTickThread(() -> {
            assertThat(Tessera.holdsNarrowedClaim()).as("no claim yet").isFalse();

            TickThread.enterRegion(Region.forLevel(Level.OVERWORLD));
            try {
                assertThat(Tessera.holdsNarrowedClaim()).as("a level-wide claim is not narrowed").isFalse();

                TickThread.enterRegion(sectioned);
                try {
                    assertThat(Tessera.holdsNarrowedClaim()).as("inside a region").isTrue();
                } finally {
                    TickThread.exitRegion();
                }

                assertThat(Tessera.holdsNarrowedClaim()).as("back to level-wide").isFalse();
            } finally {
                TickThread.exitRegion();
            }
        })).isNull();
    }

    /**
     * Runs {@code body} on a real {@link TickThread} and returns whatever it threw, because the
     * ownership model deliberately makes the thread's type the credential — there is no way to fake
     * being allowed to hold a region, which is the entire point.
     */
    private static Throwable onTickThread(Runnable body) throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new TickThread(() -> {
            try {
                body.run();
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        }, "junit-tick-thread");

        thread.start();
        thread.join(30_000L);
        return failure.get();
    }
}
