/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.tick;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jetbrains.annotations.Nullable;

/**
 * A four-slot chunk lookup cache belonging to one thread.
 * <p>
 * Vanilla keeps this cache in three arrays on the chunk source and protects it by refusing to let
 * anyone but the server thread near it. That refusal is what deadlocks a regionised engine: a
 * worker asking for a block hands the request to the server thread, which is meanwhile parked at
 * the tick barrier waiting for that very worker. Neither moves again.
 * <p>
 * Giving each thread its own copy removes the contention rather than arbitrating it. Nothing is
 * shared, so nothing needs a lock, an owner, or a hand-off. The server thread keeps using vanilla's
 * arrays untouched; only region workers use this.
 * <p>
 * Cleared whenever a thread releases a region. Pooled threads outlive the region they were lent to,
 * and a cached chunk from a region this thread no longer owns is exactly the kind of stale read
 * that makes a concurrency bug look like a world corruption bug.
 */
public final class OwnedChunkCache {
    private static final int SLOTS = 4;

    private static final ThreadLocal<OwnedChunkCache> LOCAL = ThreadLocal.withInitial(OwnedChunkCache::new);

    private final long[] positions = new long[SLOTS];
    private final ChunkStatus[] statuses = new ChunkStatus[SLOTS];
    private final ChunkAccess[] chunks = new ChunkAccess[SLOTS];

    private OwnedChunkCache() {
        this.clearSlots();
    }

    @Nullable
    public static ChunkAccess get(long chunkKey, ChunkStatus status) {
        OwnedChunkCache cache = LOCAL.get();
        for (int i = 0; i < SLOTS; i++) {
            if (cache.positions[i] == chunkKey && cache.statuses[i] == status) {
                return cache.chunks[i];
            }
        }

        return null;
    }

    public static void put(long chunkKey, ChunkAccess chunk, ChunkStatus status) {
        OwnedChunkCache cache = LOCAL.get();
        for (int i = SLOTS - 1; i > 0; i--) {
            cache.positions[i] = cache.positions[i - 1];
            cache.statuses[i] = cache.statuses[i - 1];
            cache.chunks[i] = cache.chunks[i - 1];
        }

        cache.positions[0] = chunkKey;
        cache.statuses[0] = status;
        cache.chunks[0] = chunk;
    }

    /**
     * Drops everything this thread cached. Called when a region claim is released.
     */
    public static void clear() {
        LOCAL.get().clearSlots();
    }

    private void clearSlots() {
        for (int i = 0; i < SLOTS; i++) {
            this.positions[i] = Long.MIN_VALUE;
            this.statuses[i] = null;
            this.chunks[i] = null;
        }
    }
}
