/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.tessera.state.CapturedBlockSnapshotList;
import org.junit.jupiter.api.Test;

/**
 * Covers the block-snapshot capture: that each thread captures into its own list, that the
 * substituted list really substitutes, and that the public field mods depend on has not moved.
 */
public class BlockSnapshotCaptureTest {
    private static CapturedBlockSnapshotList perThreadList() {
        ThreadLocal<ArrayList<BlockSnapshot>> backing = ThreadLocal.withInitial(ArrayList::new);
        return new CapturedBlockSnapshotList(backing::get);
    }

    /**
     * The defect this replaces: while one placement held the capture flag, every other region's
     * unrelated block write was recorded into its list and silently skipped its client
     * notification. Two threads capturing at once must see nothing of each other.
     */
    @Test
    void capturesAreConfinedToTheirThread() throws InterruptedException {
        CapturedBlockSnapshotList list = perThreadList();

        int threads = 6;
        CountDownLatch filled = new CountDownLatch(threads);
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            final int count = t + 1;
            new Thread(() -> {
                try {
                    for (int i = 0; i < count; i++) {
                        list.add(null);
                    }

                    filled.countDown();
                    // Hold every thread's captures open at the same time. Sharing would show up as
                    // a size that is the sum of all of them rather than this thread's own.
                    assertThat(checked.await(30, TimeUnit.SECONDS)).isTrue();
                    assertThat(list).as("thread sees only its own captures").hasSize(count);

                    list.clear();
                    assertThat(list).isEmpty();
                } catch (Throwable throwable) {
                    failure.compareAndSet(null, throwable);
                } finally {
                    done.countDown();
                }
            }, "capture-" + t).start();
        }

        assertThat(filled.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(list).as("the test thread captured nothing").isEmpty();
        checked.countDown();

        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(failure.get()).isNull();
    }

    /**
     * NeoForge's placement hook clones the captures and then clears them, so the clone has to be a
     * copy rather than a view — otherwise the rollback list is emptied before it is read and a
     * cancelled placement leaves its blocks behind.
     */
    @Test
    void cloneSurvivesTheClearThatFollowsIt() {
        CapturedBlockSnapshotList list = perThreadList();
        list.add(null);
        list.add(null);

        @SuppressWarnings("unchecked")
        List<BlockSnapshot> cloned = (List<BlockSnapshot>) list.clone();
        list.clear();

        assertThat(cloned).hasSize(2);
        assertThat(list).isEmpty();
    }

    /**
     * The test that makes the substitution trustworthy.
     * <p>
     * {@code CapturedBlockSnapshotList} is an {@code ArrayList} whose own storage is never used, so
     * any method left un-overridden answers from an empty list instead of from this thread's
     * captures. That failure is silent — a forgotten {@code contains} returns {@code false} and
     * loses a rollback rather than throwing — and it would arrive on its own the next time the JDK
     * adds a method to {@code ArrayList}, as 21 did with the sequenced-collection operations.
     * Checking the surface by reflection is the only form of this test that stays true.
     */
    @Test
    void everyArrayListMethodIsDelegated() {
        Set<String> overridden = new HashSet<>();
        for (Method method : CapturedBlockSnapshotList.class.getDeclaredMethods()) {
            overridden.add(signature(method));
        }

        List<String> missing = new ArrayList<>();
        for (Method method : ArrayList.class.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers()) || Modifier.isStatic(method.getModifiers()) || method.isSynthetic()) {
                continue;
            }

            if (!overridden.contains(signature(method))) {
                missing.add(signature(method));
            }
        }

        assertThat(missing)
                .as("ArrayList methods that would answer from the unused inherited storage")
                .isEmpty();
    }

    private static String signature(Method method) {
        return method.getName() + Arrays.toString(method.getParameterTypes());
    }

    /**
     * A compatibility test, not a behaviour one. The field is {@code public} and declared
     * {@code java.util.ArrayList}; a field's type is part of its descriptor, so widening it to
     * {@code List} turns every mod's {@code GETFIELD} into a {@code NoSuchFieldError} at runtime
     * rather than a compile error here. That is exactly the kind of break that only shows up in
     * somebody else's modpack, so it is asserted where it can be seen.
     */
    @Test
    void capturedSnapshotFieldKeepsItsShape() throws NoSuchFieldException {
        Field field = Level.class.getDeclaredField("capturedBlockSnapshots");
        assertThat(Modifier.isPublic(field.getModifiers())).as("mods read and write this directly").isTrue();
        assertThat(field.getType()).as("part of the field descriptor mods link against").isEqualTo(ArrayList.class);
    }

    /**
     * The two flags stay public and stay booleans: the shim reads them alongside the per-thread
     * state precisely so that a mod setting one keeps the behaviour it has today.
     */
    @Test
    void captureFlagsRemainPublicFields() throws NoSuchFieldException {
        for (String name : List.of("captureBlockSnapshots", "restoringBlockSnapshots")) {
            Field field = Level.class.getDeclaredField(name);
            assertThat(Modifier.isPublic(field.getModifiers())).as(name).isTrue();
            assertThat(field.getType()).as(name).isEqualTo(boolean.class);
        }
    }
}
