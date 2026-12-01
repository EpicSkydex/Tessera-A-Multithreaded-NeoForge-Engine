/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import java.util.AbstractList;
import java.util.Iterator;
import java.util.Spliterator;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * An append-only list that many region threads may add to while exactly one drains it.
 *
 * <h2>Why a {@code List} and not a queue</h2>
 * The obvious fix for the pending-ticker races is a {@link ConcurrentLinkedQueue} in place of the
 * {@code ArrayList}. It is also the fix that breaks mods. Vanilla's
 * {@code (this.tickingBlockEntities ? this.pendingBlockEntityTickers : this.blockEntityTickers).add(...)}
 * compiles to an {@code INVOKEINTERFACE java/util/List.add}; a field whose declared type became
 * {@code Queue} or {@code Collection} changes the owner of that instruction, and a mixin
 * {@code @Redirect} pinned to {@code List.add} then reports {@code Scanned 0 target(s)} and crashes
 * the server at class load. The compatibility surface is the instruction, not the field — so the
 * field keeps its declared type and only the instance behind it changes.
 *
 * <h2>What it guarantees, and what it deliberately does not</h2>
 * {@link #add} is lock-free and safe from any number of threads: it is one CAS on the tail of a
 * {@link ConcurrentLinkedQueue}. Everything else — iteration, {@link #size()}, {@link #clear()} —
 * is meant for the single-threaded drain that runs in the level-wide phase, where the barrier
 * guarantees no producer is in flight. Reads are weakly consistent rather than snapshot-isolated,
 * which is precisely enough for that access pattern and is why no lock appears anywhere here.
 * <p>
 * Positional access ({@link #get(int)}) is linear and exists only so the type is a well-behaved
 * {@code List} for anything that reflects over it. Nothing on the tick path uses it.
 */
public final class ConcurrentAppendList<E> extends AbstractList<E> {
    private final ConcurrentLinkedQueue<E> entries = new ConcurrentLinkedQueue<>();

    @Override
    public boolean add(E element) {
        return this.entries.add(element);
    }

    @Override
    public Iterator<E> iterator() {
        return this.entries.iterator();
    }

    /**
     * {@return the number of elements}
     * <p>
     * Linear, as it is for any concurrent queue. The drain checks {@link #isEmpty()} first, which is
     * constant time, so this is only paid where the answer is actually wanted.
     */
    @Override
    public int size() {
        return this.entries.size();
    }

    @Override
    public boolean isEmpty() {
        return this.entries.isEmpty();
    }

    @Override
    public void clear() {
        this.entries.clear();
    }

    @Override
    public boolean contains(Object element) {
        return this.entries.contains(element);
    }

    @Override
    public boolean remove(Object element) {
        return this.entries.remove(element);
    }

    @Override
    public Object[] toArray() {
        return this.entries.toArray();
    }

    @Override
    public <T> T[] toArray(T[] array) {
        return this.entries.toArray(array);
    }

    @Override
    public void forEach(Consumer<? super E> action) {
        this.entries.forEach(action);
    }

    @Override
    public Spliterator<E> spliterator() {
        return this.entries.spliterator();
    }

    @Override
    public E get(int index) {
        if (index < 0) {
            throw new IndexOutOfBoundsException(index);
        }

        int position = 0;
        for (E element : this.entries) {
            if (position++ == index) {
                return element;
            }
        }

        throw new IndexOutOfBoundsException(index);
    }
}
