/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap;
import it.unimi.dsi.fastutil.longs.AbstractLongSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongIterators;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * A {@link Long2ObjectMap} that several region workers may mutate at once.
 *
 * <h2>What this is for, and the measurement that chose it</h2>
 * {@code SectionStorage.storage} is one map for the whole level, and {@code PoiManager} is its only
 * subclass. Every villager brain reads it and {@code readColumn} writes into it on first touch of a
 * section, so under regionised ticking it is written by one worker while another walks it.
 * <p>
 * A shared container is not automatically a shared <i>problem</i>. Measured on 451 mods with two
 * villages 3 200 blocks apart: <b>5 545 454 accesses from region workers, every one of them naming
 * ground the calling worker already owned, and none outside it.</b> The contents are therefore
 * already partitioned by position — what the workers collide on is the map, not the data in it. That
 * is what makes a concurrent container sufficient here, and it is why the call sites assert the
 * section is the caller's own rather than merely counting.
 *
 * <h2>Why the fastutil type, and not just a ConcurrentHashMap</h2>
 * Because a field's type is part of its descriptor and mixins match on descriptors — the same reason
 * spelled out in {@link ConcurrentInt2ObjectMap}, where changing {@code Int2ObjectMap} to
 * {@code Map} killed a modpack at class load. The declared type stays vanilla's and the concurrency
 * moves into the implementation behind it.
 *
 * <h2>Cost</h2>
 * Keys are boxed, which is what {@code Long2ObjectMap} exists to avoid. At the rate measured above —
 * about 15 000 accesses a second — that is roughly a quarter of a megabyte a second of short-lived
 * {@code Long}s, against a measured steady-state allocation rate of 91 MB/s. It is affordable and it
 * is not free, which is the honest way to state it.
 */
public final class ConcurrentLong2ObjectMap<V> extends AbstractLong2ObjectMap<V> {
    private static final long serialVersionUID = 1L;

    private final ConcurrentHashMap<Long, V> backing = new ConcurrentHashMap<>();

    // -- the three AbstractLong2ObjectMap requires -----------------------------------------------

    @Override
    public V get(long key) {
        V value = this.backing.get(key);
        return value == null ? this.defaultReturnValue() : value;
    }

    @Override
    public int size() {
        return this.backing.size();
    }

    /**
     * The entry set, with an iterator that can <b>remove</b>.
     * <p>
     * Built over {@link ConcurrentHashMap}'s own entry iterator rather than a stream, because a
     * stream-backed iterator has no {@code remove} — and the sibling {@link ConcurrentLong2LongMap}
     * learned that the hard way, from a server that threw {@code UnsupportedOperationException} in
     * the first tick of the first world. No caller of this map removes through the iterator today;
     * it is written this way so that the next one does not have to find out.
     */
    @Override
    public ObjectSet<Long2ObjectMap.Entry<V>> long2ObjectEntrySet() {
        return new AbstractObjectSet<>() {
            @Override
            public ObjectIterator<Long2ObjectMap.Entry<V>> iterator() {
                java.util.Iterator<java.util.Map.Entry<Long, V>> entries = ConcurrentLong2ObjectMap.this.backing.entrySet().iterator();

                return new ObjectIterator<>() {
                    @Override
                    public boolean hasNext() {
                        return entries.hasNext();
                    }

                    @Override
                    public Long2ObjectMap.Entry<V> next() {
                        java.util.Map.Entry<Long, V> entry = entries.next();
                        return new AbstractLong2ObjectMap.BasicEntry<>(entry.getKey(), entry.getValue());
                    }

                    @Override
                    public void remove() {
                        entries.remove();
                    }
                };
            }

            @Override
            public int size() {
                return ConcurrentLong2ObjectMap.this.backing.size();
            }
        };
    }

    // -- forwarded, because the inherited versions would go through the entry set -----------------

    @Override
    public V put(long key, V value) {
        V previous = this.backing.put(key, value);
        return previous == null ? this.defaultReturnValue() : previous;
    }

    @Override
    public V remove(long key) {
        V previous = this.backing.remove(key);
        return previous == null ? this.defaultReturnValue() : previous;
    }

    @Override
    public boolean containsKey(long key) {
        return this.backing.containsKey(key);
    }

    @Override
    public boolean containsValue(Object value) {
        return this.backing.containsValue(value);
    }

    @Override
    public boolean isEmpty() {
        return this.backing.isEmpty();
    }

    @Override
    public void clear() {
        this.backing.clear();
    }

    @Override
    public void putAll(Map<? extends Long, ? extends V> other) {
        this.backing.putAll(other);
    }

    @Override
    public ObjectCollection<V> values() {
        return new AbstractObjectCollection<>() {
            @Override
            public ObjectIterator<V> iterator() {
                return ObjectIterators.asObjectIterator(ConcurrentLong2ObjectMap.this.backing.values().iterator());
            }

            @Override
            public int size() {
                return ConcurrentLong2ObjectMap.this.backing.size();
            }

            @Override
            public boolean contains(Object value) {
                return ConcurrentLong2ObjectMap.this.backing.containsValue(value);
            }
        };
    }

    @Override
    public LongSet keySet() {
        return new AbstractLongSet() {
            @Override
            public LongIterator iterator() {
                return LongIterators.asLongIterator(ConcurrentLong2ObjectMap.this.backing.keySet().iterator());
            }

            @Override
            public int size() {
                return ConcurrentLong2ObjectMap.this.backing.size();
            }

            @Override
            public boolean contains(long key) {
                return ConcurrentLong2ObjectMap.this.backing.containsKey(key);
            }
        };
    }

    @Override
    public void forEach(BiConsumer<? super Long, ? super V> action) {
        this.backing.forEach(action);
    }

    /**
     * Atomic, unlike the interface default.
     * <p>
     * {@code Long2ObjectMap.compute} is specified as a get followed by a put, which on a concurrent
     * map is two operations with a gap in the middle — and a caller reaching for {@code compute} is
     * reaching for it precisely because it wants read-modify-write. {@code StructureCheck.incrementReference}
     * is that caller: it counts structure references, and a lost update there is a structure that
     * forgets it was already generated. Delegating to {@link ConcurrentHashMap#compute} closes the
     * gap and serialises the remapping function per key, which also makes the nested
     * {@code Object2IntMap} inside each entry safe to mutate from the lambda.
     */
    @Override
    public V compute(long key, java.util.function.BiFunction<? super Long, ? super V, ? extends V> remapping) {
        V value = this.backing.compute(key, remapping);
        return value == null ? this.defaultReturnValue() : value;
    }

    /** Atomic, for the same reason as {@link #compute(long, java.util.function.BiFunction)}. */
    @Override
    public V computeIfAbsent(long key, it.unimi.dsi.fastutil.longs.Long2ObjectFunction<? extends V> mapping) {
        return this.backing.computeIfAbsent(key, boxed -> mapping.get(boxed.longValue()));
    }
}
