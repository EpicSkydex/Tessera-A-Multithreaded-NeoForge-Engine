/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.RandomSequences;
import org.junit.jupiter.api.Test;

/**
 * Loot randomness, drawn by several regions at once.
 *
 * <h2>What is being defended</h2>
 * A random sequence is persistent: how far it has advanced is written to disk, precisely so that a
 * loot table cannot be re-rolled by restarting the server. That is why this one structure is neither
 * partitioned nor deferred — a region split would become a way to re-roll loot, and a loot roll
 * needs its number in the middle of the tick that opened the chest.
 * <p>
 * So it stays shared, and the two things that can go wrong when it is shared are checked here: the
 * map that hands out sequences must survive concurrent first-use, and the generator behind a
 * sequence must not have two threads advancing its state at once.
 */
public class RandomSequencesConcurrencyTest {
    private static ResourceLocation seq(String path) {
        return ResourceLocation.fromNamespaceAndPath("tessera_test", path);
    }

    /**
     * The structural half. {@code get} is a {@code computeIfAbsent}, which on the map vanilla used
     * is a check-then-act that several threads can enter at once — and fastutil's open hash map
     * rehashing under that is the same defect as everywhere else in this engine.
     */
    @Test
    void concurrentFirstUseOfManySequencesIsSafe() throws InterruptedException {
        RandomSequences sequences = new RandomSequences(1234L);

        int threads = 8;
        int perThread = 400;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                    // Every thread asks for the same ids, so they collide on creation rather than
                    // merely coexisting.
                    for (int i = 0; i < perThread; i++) {
                        RandomSource source = sequences.get(seq("bulk_" + i));
                        source.nextInt();
                    }
                } catch (Throwable throwable) {
                    failure.compareAndSet(null, throwable);
                } finally {
                    done.countDown();
                }
            }, "sequence-user-" + t).start();
        }

        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).as("no thread hung").isTrue();
        assertThat(failure.get()).isNull();

        Set<String> ids = ConcurrentHashMap.newKeySet();
        sequences.forAllSequences((id, sequence) -> ids.add(id.toString()));
        assertThat(ids).as("every id was created exactly once and none was lost").hasSize(perThread);
    }

    /**
     * The generator half, and the one the lock exists for.
     * <p>
     * A Xoroshiro source advances 128 bits of state per draw. Two threads doing that at once do not
     * throw — they interleave, and the stream stops being a permutation: values repeat, which for a
     * loot table means two players opening chests in the same tick can be handed the same roll.
     * Collecting every value drawn from one sequence and checking they are all distinct is what
     * catches that; a well-formed Xoroshiro stream will not repeat a 64-bit value in a few hundred
     * thousand draws, so a duplicate here is interleaving, not luck.
     */
    @Test
    void oneSequenceDrawnFromManyThreadsStaysAPermutation() throws InterruptedException {
        RandomSequences sequences = new RandomSequences(98765L);
        ResourceLocation contested = seq("contested");

        int threads = 8;
        int perThread = 20_000;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Map<Long, Boolean> seen = new ConcurrentHashMap<>();
        Set<Long> duplicates = ConcurrentHashMap.newKeySet();

        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    RandomSource source = sequences.get(contested);
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        long drawn = source.nextLong();
                        if (seen.putIfAbsent(drawn, Boolean.TRUE) != null) {
                            duplicates.add(drawn);
                        }
                    }
                } catch (Throwable throwable) {
                    failure.compareAndSet(null, throwable);
                } finally {
                    done.countDown();
                }
            }, "loot-roller-" + t).start();
        }

        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).as("no thread hung").isTrue();
        assertThat(failure.get()).isNull();

        assertThat(duplicates).as("the stream repeated a value, which means two draws interleaved").isEmpty();
        assertThat(seen).as("every draw produced a distinct value").hasSize(threads * perThread);
    }

    /**
     * Two different sequences never share a monitor, so the lock cannot serialise regions that are
     * not competing for the same loot table. Checked by identity rather than by timing, because a
     * timing test would measure the machine rather than the design.
     */
    @Test
    void differentSequencesDoNotShareTheirGenerator() {
        RandomSequences sequences = new RandomSequences(42L);

        List<RandomSource> sources = List.of(
                sequences.get(seq("alpha")),
                sequences.get(seq("beta")));

        assertThat(sources.get(0)).isNotSameAs(sources.get(1));

        Set<Object> generators = ConcurrentHashMap.newKeySet();
        sequences.forAllSequences((id, sequence) -> generators.add(System.identityHashCode(sequence.random())));
        assertThat(generators).as("one generator per sequence").hasSize(2);
    }

    /**
     * Not a behaviour test. The lock is a deliberate, bounded exception, and its bound is that it is
     * taken on the sequence's own generator — so two regions drawing from different loot tables
     * never meet. If the map ever stopped being concurrent, or the monitor moved to something
     * level-wide, that bound would quietly disappear.
     */
    @Test
    void theSequenceMapIsConcurrent() throws NoSuchFieldException, IllegalAccessException {
        Field field = RandomSequences.class.getDeclaredField("sequences");
        field.setAccessible(true);
        Object map = field.get(new RandomSequences(1L));

        assertThat(map).as("the map handing out sequences must not be a plain hash map").isInstanceOf(ConcurrentHashMap.class);
    }
}
