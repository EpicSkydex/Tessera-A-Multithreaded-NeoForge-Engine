/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.neoforged.neoforge.tessera.state.ConcurrentLong2LongMap;
import net.neoforged.neoforge.tessera.state.ConcurrentLong2ObjectMap;
import org.junit.jupiter.api.Test;

/**
 * The two fastutil maps that replaced level-wide POI, structure and tick-queue storage.
 *
 * <h2>Why these are tested rather than trusted</h2>
 * They exist so that a declared type can stay vanilla's while the implementation behind it becomes
 * safe — {@code Long2ObjectMap} and {@code Long2LongMap} are what mixins match on, and swapping them
 * for {@code Map} is an {@code InvalidAccessorException} at class load. That trick only pays if the
 * replacement actually behaves like what it replaced, and two behaviours are easy to lose in the
 * copy:
 *
 * <ul>
 * <li><b>The default return value.</b> {@code LevelTicks.nextTickForContainer} sets it to
 * {@code Long.MAX_VALUE}, meaning "this chunk has nothing scheduled". A wrapper that answers zero for
 * a missing key tells the tick loop every chunk in the level wants servicing right now — a
 * catastrophic behaviour change that no compiler notices.</li>
 * <li><b>Atomic read-modify-write.</b> {@code Long2ObjectMap.compute} is specified as a get followed
 * by a put. {@code StructureCheck.incrementReference} counts structure references through it, and a
 * lost update there is a structure that forgets it was already generated.</li>
 * </ul>
 */
public class ConcurrentPrimitiveMapTest {
    @Test
    void aMissingKeyAnswersTheDefaultAndNotZero() {
        ConcurrentLong2LongMap map = new ConcurrentLong2LongMap();
        map.defaultReturnValue(Long.MAX_VALUE);

        assertThat(map.get(1234L))
                .as("zero here means every chunk without a queued tick claims to want servicing now")
                .isEqualTo(Long.MAX_VALUE);

        map.put(1234L, 7L);
        assertThat(map.get(1234L)).isEqualTo(7L);
        assertThat(map.remove(1234L)).isEqualTo(7L);
        assertThat(map.get(1234L)).isEqualTo(Long.MAX_VALUE);
        assertThat(map.remove(9999L)).as("removing what was never there answers the default too").isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void theObjectMapAnswersItsDefaultToo() {
        ConcurrentLong2ObjectMap<String> map = new ConcurrentLong2ObjectMap<>();
        assertThat(map.get(5L)).isNull();

        map.put(5L, "value");
        assertThat(map.get(5L)).isEqualTo("value");
        assertThat(map.containsKey(5L)).isTrue();
        assertThat(map.size()).isEqualTo(1);
        assertThat(map.keySet()).containsExactly(5L);
        assertThat(map.values()).containsExactly("value");
    }

    /**
     * The crash this test exists because of.
     * <p>
     * {@code LevelTicks.sortContainersToTick} walks {@code nextTickForContainer} through
     * {@code Long2LongMaps.fastIterator} and <b>removes through the iterator</b> as it goes. The
     * first version of these wrappers built their iterators out of a stream, which has no
     * {@code remove}, and the server threw {@code UnsupportedOperationException} in the first tick of
     * the first world. It was the good outcome — a wrapper that silently kept the entry would leave
     * a chunk queued for servicing forever, and nothing would have said so.
     * <p>
     * A container that replaces a vanilla one has to support what vanilla did with it, and "it
     * compiles" does not check that.
     */
    @Test
    void theIteratorCanRemove() {
        ConcurrentLong2LongMap map = new ConcurrentLong2LongMap();
        map.defaultReturnValue(Long.MAX_VALUE);
        for (long key = 0; key < 10; key++) {
            map.put(key, key * 100);
        }

        var iterator = it.unimi.dsi.fastutil.longs.Long2LongMaps.fastIterator(map);
        while (iterator.hasNext()) {
            if (iterator.next().getLongValue() < 500L) {
                iterator.remove();
            }
        }

        assertThat(map.size()).as("five entries removed through the iterator vanilla uses").isEqualTo(5);
        assertThat(map.get(0L)).isEqualTo(Long.MAX_VALUE);
        assertThat(map.get(9L)).isEqualTo(900L);
    }

    @Test
    void theObjectMapIteratorCanRemoveToo() {
        ConcurrentLong2ObjectMap<String> map = new ConcurrentLong2ObjectMap<>();
        map.put(1L, "keep");
        map.put(2L, "drop");

        var iterator = map.long2ObjectEntrySet().iterator();
        while (iterator.hasNext()) {
            if ("drop".equals(iterator.next().getValue())) {
                iterator.remove();
            }
        }

        assertThat(map.size()).isEqualTo(1);
        assertThat(map.get(1L)).isEqualTo("keep");
        assertThat(map.get(2L)).isNull();
    }

    /**
     * The one the interface default gets wrong. Sixteen threads incrementing the same key through
     * {@code compute} must produce sixteen, not "somewhere under sixteen".
     */
    @Test
    void computeIsAtomicAcrossThreads() throws InterruptedException {
        ConcurrentLong2ObjectMap<Integer> map = new ConcurrentLong2ObjectMap<>();
        int threads = 16;
        int perThread = 500;

        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int n = 0; n < perThread; n++) {
                            map.compute(42L, (key, value) -> value == null ? 1 : value + 1);
                        }
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                });
            }

            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).as("the pool finished").isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failure.get()).isNull();
        assertThat(map.get(42L))
                .as("a lost update here is a structure that forgets it was already generated")
                .isEqualTo(threads * perThread);
    }

    /**
     * The shape the POI storage is actually used in: many threads putting different keys while
     * others walk the map. Against the {@code Long2ObjectOpenHashMap} this replaced, the walk sees a
     * table being rehashed under it.
     */
    @Test
    void writersDoNotDisturbAWalker() throws InterruptedException {
        ConcurrentLong2ObjectMap<Optional<String>> map = new ConcurrentLong2ObjectMap<>();
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int i = 0; i < 6; i++) {
                int offset = i;
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int n = 0; n < 4000; n++) {
                            map.put(offset * 100_000L + n, Optional.of("section"));
                        }
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                });
            }

            for (int i = 0; i < 2; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int n = 0; n < 200; n++) {
                            int seen = 0;
                            for (Optional<String> value : map.values()) {
                                if (value.isPresent()) {
                                    seen++;
                                }
                            }
                            assertThat(seen).isNotNegative();
                        }
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                });
            }

            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failure.get()).isNull();
        assertThat(map.size()).isEqualTo(6 * 4000);
    }
}
