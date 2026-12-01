/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.region;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

/**
 * Coordinate arithmetic for region sections — the atom of ownership.
 * <p>
 * A section is a square block of chunks. Regions are built out of whole sections rather than
 * individual chunks for a practical reason: merge and split are the expensive operations, and
 * their cost scales with how often the owned set changes at its boundary. Chunk-granular regions
 * would reshuffle on nearly every chunk load; section-granular regions absorb that churn, at the
 * cost of owning some chunks nobody is using.
 * <p>
 * Sections are addressed by a packed long, reusing {@link ChunkPos}'s encoding so the same
 * primitive maps and sets work without boxing.
 */
public final class RegionSections {
    /**
     * A section is {@code 1 << SHIFT} chunks on a side.
     * <p>
     * Three is a deliberate middle: eight chunks is 128 blocks, comfortably larger than a single
     * player's activity footprint, so a player standing still does not sit on a seam and cause
     * repeated merge/split churn. Much larger and a region swallows so much of the world that two
     * unrelated players end up sharing a thread; much smaller and the regionizer spends its time
     * restructuring instead of ticking.
     */
    public static final int SHIFT = 3;

    /**
     * How far apart, in sections, two regions must stay.
     * <p>
     * This is the safety parameter of the whole design. Anything an entity can reach during its
     * tick — a block it reads, an entity it targets, an explosion it triggers — must land inside
     * its own region, or it is touching state another thread owns. A radius of one keeps every
     * section that borders an owned section in the same region, which covers the ordinary
     * interaction range. It does <i>not</i> cover arbitrarily long reaches, and it is not supposed
     * to: those are exactly what the ownership checks exist to surface, so they can be routed
     * through an inbox instead of being silently unsafe.
     */
    public static final int MERGE_RADIUS = 1;

    private RegionSections() {}

    public static long fromChunk(int chunkX, int chunkZ) {
        return ChunkPos.asLong(chunkX >> SHIFT, chunkZ >> SHIFT);
    }

    public static long fromChunk(ChunkPos pos) {
        return fromChunk(pos.x, pos.z);
    }

    public static long fromBlock(BlockPos pos) {
        return fromChunk(pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static int sectionX(long key) {
        return ChunkPos.getX(key);
    }

    public static int sectionZ(long key) {
        return ChunkPos.getZ(key);
    }

    public static long asLong(int sectionX, int sectionZ) {
        return ChunkPos.asLong(sectionX, sectionZ);
    }

    /**
     * {@return whether two sections are close enough that they must belong to the same region}
     */
    public static boolean withinMergeRadius(long a, long b) {
        return Math.abs(sectionX(a) - sectionX(b)) <= MERGE_RADIUS
                && Math.abs(sectionZ(a) - sectionZ(b)) <= MERGE_RADIUS;
    }

    public static String toString(long key) {
        return "[" + sectionX(key) + ", " + sectionZ(key) + "]";
    }
}
