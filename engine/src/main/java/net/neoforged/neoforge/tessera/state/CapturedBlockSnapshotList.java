/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Spliterator;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.common.util.BlockSnapshot;

/**
 * The list behind {@code Level.capturedBlockSnapshots}, redirected to the calling thread's
 * {@link BlockSnapshotCapture}.
 *
 * <h2>Why a subclass instead of a better type</h2>
 * The field is declared {@code public java.util.ArrayList<BlockSnapshot>} and mods read it, add to
 * it and call {@code clone()} on it. A field's type is part of its descriptor: widening it to
 * {@code List} turns every mod's {@code GETFIELD} into a {@code NoSuchFieldError} at runtime.
 * Neither the name, the modifiers nor the type may move, which leaves exactly one place to
 * intervene — the instance the field holds. So this is an {@code ArrayList} in every respect a
 * caller can observe, whose own storage is simply never used.
 * <p>
 * That makes the override list load-bearing rather than defensive. {@code ArrayList} implements its
 * public surface directly against its backing array, so any method left un-overridden would quietly
 * answer from the empty inherited state instead of from this thread's captures — a missing
 * {@code contains} would not throw, it would return {@code false} and lose a rollback. Everything
 * {@code ArrayList} implements itself is therefore delegated. What is inherited from
 * {@code AbstractCollection} and the {@code List} defaults ({@code containsAll}, {@code toString},
 * {@code stream}, {@code reversed}) is not, because those are already expressed in terms of
 * {@code iterator}, {@code contains} and {@code spliterator}, which are.
 */
public final class CapturedBlockSnapshotList extends ArrayList<BlockSnapshot> {
    private static final long serialVersionUID = 1L;

    private final Supplier<ArrayList<BlockSnapshot>> delegate;

    /**
     * @param level the level whose per-thread capture this list resolves against; resolved on each
     *              call rather than now, because this is constructed from a field initialiser,
     *              before the level has finished building itself
     */
    public CapturedBlockSnapshotList(Level level) {
        this(() -> BlockSnapshotCapture.of(level).snapshots());
    }

    /**
     * Resolves against an arbitrary supplier instead of a level.
     * <p>
     * Exists so the delegation can be verified without standing up a {@code Level}, which a unit
     * test cannot construct. The property being checked — that every inherited method reaches the
     * supplied list rather than this object's own unused storage — is independent of where the list
     * comes from.
     */
    public CapturedBlockSnapshotList(Supplier<ArrayList<BlockSnapshot>> delegate) {
        super(0);
        this.delegate = delegate;
    }

    private ArrayList<BlockSnapshot> delegate() {
        return this.delegate.get();
    }

    // -- sizing ---------------------------------------------------------------------------------

    @Override
    public void trimToSize() {
        this.delegate().trimToSize();
    }

    @Override
    public void ensureCapacity(int minCapacity) {
        this.delegate().ensureCapacity(minCapacity);
    }

    @Override
    public int size() {
        return this.delegate().size();
    }

    @Override
    public boolean isEmpty() {
        return this.delegate().isEmpty();
    }

    // -- queries --------------------------------------------------------------------------------

    @Override
    public boolean contains(Object element) {
        return this.delegate().contains(element);
    }

    @Override
    public int indexOf(Object element) {
        return this.delegate().indexOf(element);
    }

    @Override
    public int lastIndexOf(Object element) {
        return this.delegate().lastIndexOf(element);
    }

    @Override
    public BlockSnapshot get(int index) {
        return this.delegate().get(index);
    }

    @Override
    public BlockSnapshot getFirst() {
        return this.delegate().getFirst();
    }

    @Override
    public BlockSnapshot getLast() {
        return this.delegate().getLast();
    }

    /**
     * {@return a detached copy of this thread's captures}
     * <p>
     * NeoForge's placement hook clones the list before clearing it, so this has to hand back
     * something that survives the clear — a copy of the delegate, never a view of it.
     */
    @Override
    public Object clone() {
        return new ArrayList<>(this.delegate());
    }

    @Override
    public Object[] toArray() {
        return this.delegate().toArray();
    }

    @Override
    public <T> T[] toArray(T[] array) {
        return this.delegate().toArray(array);
    }

    // -- mutation -------------------------------------------------------------------------------

    @Override
    public BlockSnapshot set(int index, BlockSnapshot element) {
        return this.delegate().set(index, element);
    }

    @Override
    public boolean add(BlockSnapshot element) {
        return this.delegate().add(element);
    }

    @Override
    public void add(int index, BlockSnapshot element) {
        this.delegate().add(index, element);
    }

    @Override
    public void addFirst(BlockSnapshot element) {
        this.delegate().addFirst(element);
    }

    @Override
    public void addLast(BlockSnapshot element) {
        this.delegate().addLast(element);
    }

    @Override
    public BlockSnapshot remove(int index) {
        return this.delegate().remove(index);
    }

    @Override
    public boolean remove(Object element) {
        return this.delegate().remove(element);
    }

    @Override
    public BlockSnapshot removeFirst() {
        return this.delegate().removeFirst();
    }

    @Override
    public BlockSnapshot removeLast() {
        return this.delegate().removeLast();
    }

    @Override
    public void clear() {
        this.delegate().clear();
    }

    @Override
    public boolean addAll(Collection<? extends BlockSnapshot> elements) {
        return this.delegate().addAll(elements);
    }

    @Override
    public boolean addAll(int index, Collection<? extends BlockSnapshot> elements) {
        return this.delegate().addAll(index, elements);
    }

    @Override
    public boolean removeAll(Collection<?> elements) {
        return this.delegate().removeAll(elements);
    }

    @Override
    public boolean retainAll(Collection<?> elements) {
        return this.delegate().retainAll(elements);
    }

    @Override
    public boolean removeIf(Predicate<? super BlockSnapshot> filter) {
        return this.delegate().removeIf(filter);
    }

    @Override
    public void replaceAll(UnaryOperator<BlockSnapshot> operator) {
        this.delegate().replaceAll(operator);
    }

    @Override
    public void sort(Comparator<? super BlockSnapshot> comparator) {
        this.delegate().sort(comparator);
    }

    // -- iteration ------------------------------------------------------------------------------

    @Override
    public Iterator<BlockSnapshot> iterator() {
        return this.delegate().iterator();
    }

    @Override
    public ListIterator<BlockSnapshot> listIterator() {
        return this.delegate().listIterator();
    }

    @Override
    public ListIterator<BlockSnapshot> listIterator(int index) {
        return this.delegate().listIterator(index);
    }

    @Override
    public List<BlockSnapshot> subList(int fromIndex, int toIndex) {
        return this.delegate().subList(fromIndex, toIndex);
    }

    @Override
    public void forEach(Consumer<? super BlockSnapshot> action) {
        this.delegate().forEach(action);
    }

    @Override
    public Spliterator<BlockSnapshot> spliterator() {
        return this.delegate().spliterator();
    }

    @Override
    public List<BlockSnapshot> reversed() {
        return this.delegate().reversed();
    }

    // -- identity -------------------------------------------------------------------------------

    @Override
    public boolean equals(Object other) {
        return other == this || this.delegate().equals(other);
    }

    @Override
    public int hashCode() {
        return this.delegate().hashCode();
    }
}
