/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.region;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * A region is the unit of <i>ownership</i>. Everything it owns — chunks, the entities and block
 * entities inside them, and the data derived from them — may be touched by exactly one thread at a
 * time: the thread currently ticking it.
 * <p>
 * Threads do not share one world and coordinate through locks; the world is partitioned and each
 * partition has exactly one thread. Interaction across regions is therefore impossible on the tick
 * path <i>by construction</i> — anything that needs to interact is merged into a single region
 * before it can, or goes through an {@link RegionInbox}.
 *
 * <h2>Three shapes</h2>
 * A region describes a claim, and claims nest:
 * <ul>
 * <li><b>Global</b> — covers every level. Held for server-wide work outside level ticks, where
 * commands and the player list legitimately span dimensions.
 * <li><b>Level-wide</b> — covers one entire dimension. What the tick thread holds today, while
 * {@code ServerLevel.tick} still ticks a whole level in one pass.
 * <li><b>Sectioned</b> — covers a specific set of {@linkplain RegionSections sections} within one
 * dimension. These are what {@link ThreadedRegionizer} creates, merges and splits, and what worker
 * threads will hold once the tick loop is restructured to iterate regions.
 * </ul>
 * The three exist simultaneously on purpose. Position lookups already resolve through the
 * regionizer to a sectioned region, so the plumbing is real and exercised; the tick thread simply
 * holds a claim broad enough to contain all of them. Narrowing that claim later changes which
 * region is entered, not a single check.
 */
public final class Region {
    private static final AtomicLong SEQUENCE = new AtomicLong();

    private static final Region GLOBAL = new Region("global", null, null);

    private final String name;

    /** The level this region belongs to, or {@code null} for the global claim. */
    @Nullable
    private final ResourceKey<Level> dimension;

    /** The sections owned, or {@code null} if this claim covers its whole level. */
    @Nullable
    private final LongSet sections;

    private final RegionInbox inbox = new RegionInbox();

    /**
     * Slots for {@link RegionizedState} values, indexed by registration order.
     * <p>
     * An array rather than a map: this is read on every access to region-owned state, and the index
     * is known at registration, so the lookup costs one bounds check instead of a hash.
     */
    private Object[] states = new Object[8];

    @Nullable
    Object state(int index) {
        return index < this.states.length ? this.states[index] : null;
    }

    void setState(int index, @Nullable Object value) {
        if (index >= this.states.length) {
            Object[] grown = new Object[Math.max(index + 1, this.states.length * 2)];
            System.arraycopy(this.states, 0, grown, 0, this.states.length);
            this.states = grown;
        }

        this.states[index] = value;
    }

    private Region(String name, @Nullable ResourceKey<Level> dimension, @Nullable LongSet sections) {
        this.name = name;
        this.dimension = dimension;
        this.sections = sections;
    }

    public static Region global() {
        return GLOBAL;
    }

    /**
     * {@return a claim covering all of {@code dimension}}
     */
    public static Region forLevel(ResourceKey<Level> dimension) {
        Objects.requireNonNull(dimension, "dimension");
        return new Region(dimension.location().toString(), dimension, null);
    }

    /**
     * {@return a new, empty sectioned region in {@code dimension}} Created by the regionizer only.
     */
    static Region sectioned(ResourceKey<Level> dimension) {
        return new Region(dimension.location().getPath() + "#" + SEQUENCE.incrementAndGet(), dimension, new LongOpenHashSet());
    }

    public RegionInbox inbox() {
        return this.inbox;
    }

    @Nullable
    public ResourceKey<Level> dimension() {
        return this.dimension;
    }

    /**
     * {@return whether this claim covers the whole of its level rather than named sections}
     */
    public boolean isLevelWide() {
        return this.sections == null;
    }

    /**
     * {@return the sections owned}
     *
     * @throws IllegalStateException if this claim is not sectioned
     */
    public LongSet sections() {
        if (this.sections == null) {
            throw new IllegalStateException(this + " is not sectioned");
        }

        return this.sections;
    }

    public int sectionCount() {
        return this.sections == null ? -1 : this.sections.size();
    }

    // -- mutation, regionizer only; performed at safe points while nothing ticks this region ----

    void addSection(long section) {
        this.sections().add(section);
    }

    void removeSection(long section) {
        this.sections().remove(section);
    }

    void absorb(Region other) {
        this.sections().addAll(other.sections());
        other.inbox().transferTo(this.inbox);
        other.sections().clear();
    }

    // -- ownership queries ---------------------------------------------------------------------

    /**
     * {@return whether this claim owns the given section of the given level}
     */
    public boolean covers(ResourceKey<Level> otherDimension, long section) {
        if (this.dimension == null) {
            return true;
        }

        if (this.dimension != otherDimension) {
            return false;
        }

        return this.sections == null || this.sections.contains(section);
    }

    /**
     * {@return whether this claim relates to the given level at all}
     * <p>
     * Used by call sites that have no position to offer. It is deliberately weaker than the
     * sectioned check — a claim on part of a level answers yes — because refusing them outright
     * would report legitimate work, and answering precisely is impossible without a position.
     */
    public boolean coversLevel(ResourceKey<Level> otherDimension) {
        return this.dimension == null || this.dimension == otherDimension;
    }

    /**
     * {@return whether this claim's ownership is a superset of {@code other}'s}
     * <p>
     * Region entry is policed with this: narrowing from a broader claim to a contained one is
     * legitimate, because the thread already held everything the narrower claim covers. Claiming a
     * region that is not contained would mean holding two disjoint exclusive claims at once, which
     * is the state this model exists to make impossible.
     */
    public boolean contains(Region other) {
        if (this.dimension == null) {
            return true;
        }

        if (this.dimension != other.dimension) {
            return false;
        }

        if (this.sections == null) {
            return true;
        }

        return other.sections != null && this.sections.containsAll(other.sections);
    }

    public String name() {
        return this.name;
    }

    @Override
    public String toString() {
        return this.sections == null
                ? "Region[" + this.name + "]"
                : "Region[" + this.name + ", " + this.sections.size() + " sections]";
    }
}
