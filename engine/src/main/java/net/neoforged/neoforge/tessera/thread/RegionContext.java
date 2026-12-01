/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.thread;

import java.util.Objects;
import net.neoforged.neoforge.tessera.region.Region;
import org.jetbrains.annotations.Nullable;

/**
 * The execution state of a region tick: the handle a {@link TickThread} holds for as long as it
 * owns a region.
 * <p>
 * The split between this class and {@link Region} is deliberate and worth keeping. A
 * {@code Region} is the <i>owned data</i> — long-lived, and the thing the merge/split machinery
 * operates on. A {@code RegionContext} is the <i>thread's claim on it</i> — created when a thread
 * takes ownership, discarded when it releases. Keeping them apart now means later stages can
 * introduce per-tick state without reshaping {@code Region}.
 * <p>
 * Contexts form a stack via {@link #parent()}, so a thread can narrow from a broad claim to a
 * contained one and restore the broader claim afterwards — which is exactly what happens when the
 * tick thread narrows from the global region to a single level for the duration of that level's
 * tick.
 * <p>
 * This is also where region-confined scratch state belongs once memory work starts: a mutable
 * {@code BlockPos} pool, reusable collision and pathfinding buffers, the region-local
 * {@code RandomSource}. All of it can be unsynchronized precisely because ownership guarantees a
 * single accessor — which is why pooling is safe here and was not safe in a shared-world design.
 */
public final class RegionContext {
    private final Region region;

    @Nullable
    private final RegionContext parent;

    RegionContext(Region region, @Nullable RegionContext parent) {
        this.region = Objects.requireNonNull(region, "region");
        this.parent = parent;
    }

    /**
     * {@return the region this context grants ownership of}
     */
    public Region region() {
        return this.region;
    }

    /**
     * {@return the broader claim this one was narrowed from, or {@code null} if none}
     */
    @Nullable
    RegionContext parent() {
        return this.parent;
    }

    @Override
    public String toString() {
        return "RegionContext[" + this.region.name() + "]";
    }
}
