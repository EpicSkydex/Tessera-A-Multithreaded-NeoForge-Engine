/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import java.util.AbstractList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.function.Supplier;

/**
 * A {@code List} that is whichever list the caller's claim points at.
 *
 * <h2>Why this shape</h2>
 * Some vanilla loops write into a level-wide list from inside a body that mods attach to —
 * {@code this.blockEventsToReschedule.add(..)} sits in the middle of {@code runBlockEvents}, next to
 * the {@code shouldTickBlocksAt} call Lithium redirects. The field has to keep its declared type so
 * that instruction keeps its owner and descriptor, which leaves only the instance to change.
 *
 * <h2>Why the override list is short and still complete</h2>
 * Unlike {@code ArrayList}, which implements its whole public surface directly against its backing
 * array, {@link AbstractList} is written in terms of five primitives: {@code get}, {@code size},
 * {@code set}, {@code add(int, E)} and {@code remove(int)}. Forward those and everything inherited —
 * {@code equals}, {@code hashCode}, {@code subList}, {@code indexOf}, {@code listIterator} — is
 * correct by construction rather than by having remembered it. The handful of extra overrides below
 * are there because forwarding them directly is both faster and, in {@code iterator}'s case,
 * necessary: the inherited iterator checks <i>this</i> object's modification count, which never
 * changes, and would therefore stay silent exactly when it should complain.
 */
public final class RegionDispatchingList<E> extends AbstractList<E> {
    private final Supplier<List<E>> delegate;

    public RegionDispatchingList(Supplier<List<E>> delegate) {
        this.delegate = delegate;
    }

    private List<E> target() {
        return this.delegate.get();
    }

    // -- AbstractList's primitives --------------------------------------------------------------

    @Override
    public E get(int index) {
        return this.target().get(index);
    }

    @Override
    public int size() {
        return this.target().size();
    }

    @Override
    public E set(int index, E element) {
        return this.target().set(index, element);
    }

    @Override
    public void add(int index, E element) {
        this.target().add(index, element);
    }

    @Override
    public E remove(int index) {
        return this.target().remove(index);
    }

    // -- forwarded because it is cheaper, or because the inherited version would be wrong --------

    @Override
    public boolean add(E element) {
        return this.target().add(element);
    }

    @Override
    public boolean remove(Object element) {
        return this.target().remove(element);
    }

    @Override
    public boolean isEmpty() {
        return this.target().isEmpty();
    }

    @Override
    public boolean contains(Object element) {
        return this.target().contains(element);
    }

    @Override
    public void clear() {
        this.target().clear();
    }

    @Override
    public boolean addAll(Collection<? extends E> elements) {
        return this.target().addAll(elements);
    }

    @Override
    public Iterator<E> iterator() {
        return this.target().iterator();
    }

    @Override
    public Object[] toArray() {
        return this.target().toArray();
    }

    @Override
    public <T> T[] toArray(T[] array) {
        return this.target().toArray(array);
    }
}
