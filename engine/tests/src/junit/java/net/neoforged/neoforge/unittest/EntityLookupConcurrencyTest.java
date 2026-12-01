/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The level's identity index, hammered the way region threads hammer it.
 *
 * <h2>What this reproduces</h2>
 * Entities spawn and die on whichever region owns the ground they are standing on, so
 * {@code add} and {@code remove} run on many threads at once. Meanwhile the spawn-state
 * computation sweeps {@code getAllEntities()} level-wide every tick. With vanilla's
 * {@code Int2ObjectLinkedOpenHashMap} and {@code HashMap} that combination rehashes a map out from
 * under an iterator, and the observed symptom was a null entity inside
 * {@code NaturalSpawner.createState} - a phase later, in code that did nothing wrong.
 * <p>
 * A test rather than a server run, because the defect is a data race: a run that survives proves
 * only that the interleaving did not happen that time. This drives the interleaving deliberately
 * and checks the two things corruption would break - that the sweep never sees a hole, and that the
 * index still agrees with what was actually put in it.
 */
public class EntityLookupConcurrencyTest {
    /**
     * The least entity that {@link EntityLookup} can hold. It only ever reads the id and the uuid.
     */
    private static final class StubEntity implements EntityAccess {
        private final int id;
        private final UUID uuid;

        StubEntity(int id) {
            this(id, new UUID(0L, id));
        }

        StubEntity(int id, UUID uuid) {
            this.id = id;
            this.uuid = uuid;
        }

        @Override
        public int getId() {
            return this.id;
        }

        @Override
        public UUID getUUID() {
            return this.uuid;
        }

        @Override
        public BlockPos blockPosition() {
            return BlockPos.ZERO;
        }

        @Override
        public AABB getBoundingBox() {
            return new AABB(BlockPos.ZERO);
        }

        @Override
        public void setLevelCallback(EntityInLevelCallback callback) {}

        @Override
        public Stream<? extends EntityAccess> getSelfAndPassengers() {
            return Stream.of(this);
        }

        @Override
        public Stream<? extends EntityAccess> getPassengersAndSelf() {
            return Stream.of(this);
        }

        @Override
        public void setRemoved(Entity.RemovalReason reason) {}

        @Override
        public boolean shouldBeSaved() {
            return true;
        }

        @Override
        public boolean isAlwaysTicking() {
            return false;
        }
    }

    @Test
    void concurrentSpawnAndDeathDoNotCorruptTheLevelWideSweep() throws InterruptedException {
        EntityLookup<StubEntity> lookup = new EntityLookup<>();

        int writers = 8;
        int perWriter = 4000;

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch writersDone = new CountDownLatch(writers);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean sweeping = new AtomicBoolean(true);
        AtomicLong sweeps = new AtomicLong();

        // Every writer owns a disjoint id range, the way regions own disjoint ground. Half of what
        // each adds is removed again, so the index is churning rather than only growing.
        for (int w = 0; w < writers; w++) {
            final int base = w * perWriter;
            new Thread(() -> {
                try {
                    start.await();
                    List<StubEntity> mine = new ArrayList<>(perWriter);
                    for (int i = 0; i < perWriter; i++) {
                        StubEntity entity = new StubEntity(base + i);
                        lookup.add(entity);
                        mine.add(entity);
                    }

                    for (int i = 0; i < perWriter; i += 2) {
                        lookup.remove(mine.get(i));
                    }
                } catch (Throwable throwable) {
                    failure.compareAndSet(null, throwable);
                } finally {
                    writersDone.countDown();
                }
            }, "entity-writer-" + w).start();
        }

        // The level-wide sweep, running the whole time. This is the thread that used to crash.
        Thread sweeper = new Thread(() -> {
            try {
                start.await();
                while (sweeping.get()) {
                    int seen = 0;
                    for (StubEntity entity : lookup.getAllEntities()) {
                        // Dereferencing is the point: the old failure handed out a null here.
                        if (entity.getId() < 0) {
                            throw new IllegalStateException("negative id");
                        }

                        seen++;
                    }

                    if (seen < 0) {
                        throw new IllegalStateException("impossible");
                    }

                    sweeps.incrementAndGet();
                }
            } catch (Throwable throwable) {
                failure.compareAndSet(null, throwable);
            }
        }, "entity-sweeper");
        sweeper.start();

        start.countDown();
        assertThat(writersDone.await(60, TimeUnit.SECONDS)).as("all writers finished").isTrue();
        sweeping.set(false);
        sweeper.join(30_000L);

        assertThat(failure.get()).as("no thread failed").isNull();
        assertThat(sweeps.get()).as("the sweep actually ran while the index churned").isPositive();

        // Half of every writer's entities survived, and each is still reachable by both keys.
        int expected = writers * perWriter / 2;
        assertThat(lookup.count()).as("surviving entity count").isEqualTo(expected);

        int counted = 0;
        for (StubEntity ignored : lookup.getAllEntities()) {
            counted++;
        }

        assertThat(counted).as("the id index agrees with the uuid index").isEqualTo(expected);

        for (int w = 0; w < writers; w++) {
            int survivingId = w * perWriter + 1;
            assertThat(lookup.getEntity(survivingId)).as("survivor %d reachable by id", survivingId).isNotNull();
            assertThat(lookup.getEntity(new UUID(0L, survivingId))).as("survivor %d reachable by uuid", survivingId).isNotNull();

            int removedId = w * perWriter;
            assertThat(lookup.getEntity(removedId)).as("removed %d gone from the id index", removedId).isNull();
            assertThat(lookup.getEntity(new UUID(0L, removedId))).as("removed %d gone from the uuid index", removedId).isNull();
        }
    }

    /**
     * Vanilla's {@code containsKey}-then-{@code put} is a check-then-act that two region threads can
     * both pass, admitting the duplicate the check exists to reject. Only one add may win.
     */
    @Test
    void duplicateUuidIsRejectedEvenWhenTwoThreadsRaceForIt() throws InterruptedException {
        for (int attempt = 0; attempt < 200; attempt++) {
            EntityLookup<StubEntity> lookup = new EntityLookup<>();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);

            // Same uuid, different ids. If both adds pass the check, the uuid index holds one entry
            // while the id index holds two - the index disagreeing with itself, which is precisely
            // how a duplicated entity gets into a world.
            UUID contested = UUID.randomUUID();
            StubEntity first = new StubEntity(1, contested);
            StubEntity second = new StubEntity(2, contested);

            for (StubEntity candidate : List.of(first, second)) {
                new Thread(() -> {
                    try {
                        start.await();
                        lookup.add(candidate);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                }).start();
            }

            start.countDown();
            assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(lookup.count()).as("attempt %d: exactly one entity holds the uuid", attempt).isEqualTo(1);

            int inIdIndex = 0;
            for (StubEntity ignored : lookup.getAllEntities()) {
                inIdIndex++;
            }

            assertThat(inIdIndex).as("attempt %d: the loser left nothing behind in the id index", attempt).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("a null uuid answers null, as vanilla's HashMap did, instead of throwing")
    void nullUuidAnswersNullRatherThanThrowing() {
        // Vanilla held byUuid in a HashMap, whose get(null) returns null. The concurrent map this
        // engine needs throws NullPointerException instead, and mods depend on the tolerated form:
        // Supplementaries asks a tamable entity for its owner before one is set and hands the null
        // straight to getEntity, which took a 451-mod server down on every tick of one parrot.
        //
        // Swapping a map is only behaviour-preserving if its null contract is carried across, and
        // nothing but a test says so out loud.
        EntityLookup<StubEntity> lookup = new EntityLookup<>();
        StubEntity present = new StubEntity(1, UUID.randomUUID());
        lookup.add(present);

        assertThat(lookup.getEntity((UUID) null)).isNull();
        assertThat(lookup.getEntity(present.getUUID())).isSameAs(present);
    }
}
