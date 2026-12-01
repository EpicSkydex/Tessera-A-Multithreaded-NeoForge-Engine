/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import it.unimi.dsi.fastutil.longs.AbstractLong2LongMap;
import it.unimi.dsi.fastutil.longs.AbstractLongSet;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongIterators;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A {@link Long2LongMap} that region workers may write while the level phase reads it.
 *
 * <h2>What this is for</h2>
 * {@code LevelTicks.nextTickForContainer} holds, per chunk, when that chunk's tick queue next wants
 * servicing. It is written from {@code LevelTicks.schedule} — which any mob AI reaches by scheduling
 * a block tick, an enderman placing a block or a silverfish infesting one — and that call arrives on
 * whichever region worker is ticking the mob. One map, every worker, no synchronisation.
 * <p>
 * The reads in {@code collectTicks} are not the hazard: level-wide phases are exclusive of region
 * ticking, so that sweep never runs beside a worker. The hazard is worker against worker, on
 * different chunks, colliding on the map that holds them.
 *
 * <h2>Why the fastutil type</h2>
 * The same reason as {@link ConcurrentLong2ObjectMap} and {@link ConcurrentInt2ObjectMap}: the
 * declared type is part of the descriptor and mixins match on descriptors. The concurrency goes
 * behind the interface, not in front of it.
 *
 * <h2>The default return value is load-bearing here</h2>
 * Vanilla sets it to {@code Long.MAX_VALUE}, meaning "this chunk has nothing scheduled". A missing
 * key must answer that and not zero, or every chunk without a queued tick claims to want servicing
 * immediately.
 */
public final class ConcurrentLong2LongMap extends AbstractLong2LongMap {
    private static final long serialVersionUID = 1L;

    private final ConcurrentHashMap<Long, Long> backing = new ConcurrentHashMap<>();

    @Override
    public long get(long key) {
        Long value = this.backing.get(key);
        return value == null ? this.defaultReturnValue() : value;
    }

    @Override
    public long put(long key, long value) {
        Long previous = this.backing.put(key, value);
        return previous == null ? this.defaultReturnValue() : previous;
    }

    @Override
    public long remove(long key) {
        Long previous = this.backing.remove(key);
        return previous == null ? this.defaultReturnValue() : previous;
    }

    @Override
    public boolean containsKey(long key) {
        return this.backing.containsKey(key);
    }

    @Override
    public boolean containsValue(long value) {
        return this.backing.containsValue(value);
    }

    @Override
    public int size() {
        return this.backing.size();
    }

    @Override
    public boolean isEmpty() {
        return this.backing.isEmpty();
    }

    @Override
    public void clear() {
        this.backing.clear();
    }

    /**
     * The entry set, with an iterator that can <b>remove</b>.
     * <p>
     * The first version of this built the iterator out of a stream, which drops
     * {@link java.util.Iterator#remove()} — and {@code LevelTicks.sortContainersToTick} walks this
     * very map and removes through the iterator as it goes. The server threw
     * {@code UnsupportedOperationException: remove} in the first tick of the first world, which is
     * the good outcome: a wrapper that silently kept the entry would have left a chunk queued for
     * servicing forever.
     * <p>
     * Wrapping {@link ConcurrentHashMap}'s own entry iterator rather than a stream gives removal
     * back, and its weak consistency is the right guarantee for a map region workers are writing.
     */
    @Override
    public ObjectSet<Long2LongMap.Entry> long2LongEntrySet() {
        return new AbstractObjectSet<>() {
            @Override
            public ObjectIterator<Long2LongMap.Entry> iterator() {
                java.util.Iterator<java.util.Map.Entry<Long, Long>> entries = ConcurrentLong2LongMap.this.backing.entrySet().iterator();

                return new ObjectIterator<>() {
                    @Override
                    public boolean hasNext() {
                        return entries.hasNext();
                    }

                    @Override
                    public Long2LongMap.Entry next() {
                        java.util.Map.Entry<Long, Long> entry = entries.next();
                        return new AbstractLong2LongMap.BasicEntry(entry.getKey(), entry.getValue());
                    }

                    @Override
                    public void remove() {
                        entries.remove();
                    }
                };
            }

            @Override
            public int size() {
                return ConcurrentLong2LongMap.this.backing.size();
            }
        };
    }

    @Override
    public LongSet keySet() {
        return new AbstractLongSet() {
            @Override
            public LongIterator iterator() {
                return LongIterators.asLongIterator(ConcurrentLong2LongMap.this.backing.keySet().iterator());
            }

            @Override
            public int size() {
                return ConcurrentLong2LongMap.this.backing.size();
            }

            @Override
            public boolean contains(long key) {
                return ConcurrentLong2LongMap.this.backing.containsKey(key);
            }
        };
    }

    @Override
    public LongCollection values() {
        return new it.unimi.dsi.fastutil.longs.AbstractLongCollection() {
            @Override
            public LongIterator iterator() {
                return LongIterators.asLongIterator(ConcurrentLong2LongMap.this.backing.values().iterator());
            }

            @Override
            public int size() {
                return ConcurrentLong2LongMap.this.backing.size();
            }
        };
    }
}
