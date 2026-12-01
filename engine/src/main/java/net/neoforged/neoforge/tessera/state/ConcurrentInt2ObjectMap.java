/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import it.unimi.dsi.fastutil.ints.AbstractInt2ObjectMap;
import it.unimi.dsi.fastutil.ints.AbstractIntSet;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntIterators;
import it.unimi.dsi.fastutil.ints.IntSet;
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
 * An {@link Int2ObjectMap} that several threads may mutate while another walks it.
 *
 * <h2>Why the fastutil type, and not just a ConcurrentHashMap</h2>
 * Because a field's type is part of its descriptor, and mixins match on descriptors. Minecraft
 * declares several level-wide indices as {@code Int2ObjectMap} — {@code ChunkMap.entityMap},
 * {@code EntityLookup.byId}, {@code EntityTickList.active} — and mods reach into them with
 * {@code @Accessor} and {@code @Shadow}. Swapping the declared type for {@code Map} looks like an
 * internal detail and is in fact an {@code InvalidAccessorException} at class load: Create: Steam 'n'
 * Rails and Powergrid both hold an {@code @Accessor getEntityMap()Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;}
 * and a modpack boot died on it. There are no private fields when mixins are in the room.
 * <p>
 * So the declared type goes back to vanilla's and the concurrency moves where it belongs: into the
 * implementation behind it. Readers never block, writers never block each other, iteration is weakly
 * consistent — the same guarantee, reached without touching a single descriptor.
 *
 * <h2>Cost</h2>
 * Keys are boxed, which is what {@code Int2ObjectMap} exists to avoid. That is the price of the
 * compatibility and it is paid where it is affordable: every one of these indices is read on packet
 * and command paths, or swept once per tick, never per entity per tick. Correct and compatible beats
 * unboxed and crashing.
 */
public final class ConcurrentInt2ObjectMap<V> extends AbstractInt2ObjectMap<V> {
    private static final long serialVersionUID = 1L;

    private final ConcurrentHashMap<Integer, V> backing = new ConcurrentHashMap<>();

    // -- the three AbstractInt2ObjectMap requires ------------------------------------------------

    @Override
    public V get(int key) {
        V value = this.backing.get(key);
        return value == null ? this.defaultReturnValue() : value;
    }

    @Override
    public int size() {
        return this.backing.size();
    }

    @Override
    public ObjectSet<Int2ObjectMap.Entry<V>> int2ObjectEntrySet() {
        return new AbstractObjectSet<>() {
            @Override
            public ObjectIterator<Int2ObjectMap.Entry<V>> iterator() {
                return ObjectIterators.asObjectIterator(ConcurrentInt2ObjectMap.this.backing.entrySet().stream().<Int2ObjectMap.Entry<V>>map(e -> new AbstractInt2ObjectMap.BasicEntry<>(e.getKey(), e.getValue()))
                        .iterator());
            }

            @Override
            public int size() {
                return ConcurrentInt2ObjectMap.this.backing.size();
            }
        };
    }

    // -- forwarded, because the inherited versions would go through the entry set ----------------

    @Override
    public V put(int key, V value) {
        V previous = this.backing.put(key, value);
        return previous == null ? this.defaultReturnValue() : previous;
    }

    @Override
    public V remove(int key) {
        V previous = this.backing.remove(key);
        return previous == null ? this.defaultReturnValue() : previous;
    }

    @Override
    public boolean containsKey(int key) {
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
    public void putAll(Map<? extends Integer, ? extends V> other) {
        this.backing.putAll(other);
    }

    /**
     * {@return a live view of the values} Live rather than a snapshot: {@code ChunkMap.tick} walks
     * this every tick, and copying a few thousand tracked entities twenty times a second to avoid
     * thinking about iteration would be a strange way to pay for safety. The iterator is weakly
     * consistent, which is exactly what a sweep over a set that regions are mutating can promise.
     */
    @Override
    public ObjectCollection<V> values() {
        return new AbstractObjectCollection<>() {
            @Override
            public ObjectIterator<V> iterator() {
                return ObjectIterators.asObjectIterator(ConcurrentInt2ObjectMap.this.backing.values().iterator());
            }

            @Override
            public int size() {
                return ConcurrentInt2ObjectMap.this.backing.size();
            }

            @Override
            public boolean contains(Object value) {
                return ConcurrentInt2ObjectMap.this.backing.containsValue(value);
            }
        };
    }

    @Override
    public IntSet keySet() {
        return new AbstractIntSet() {
            @Override
            public IntIterator iterator() {
                return IntIterators.asIntIterator(ConcurrentInt2ObjectMap.this.backing.keySet().iterator());
            }

            @Override
            public int size() {
                return ConcurrentInt2ObjectMap.this.backing.size();
            }

            @Override
            public boolean contains(int key) {
                return ConcurrentInt2ObjectMap.this.backing.containsKey(key);
            }
        };
    }

    @Override
    public void forEach(BiConsumer<? super Integer, ? super V> action) {
        this.backing.forEach(action);
    }
}
