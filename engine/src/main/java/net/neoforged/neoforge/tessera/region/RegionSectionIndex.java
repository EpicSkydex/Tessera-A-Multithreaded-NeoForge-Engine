/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.region;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.jetbrains.annotations.Nullable;

/**
 * The entity section index, split so that each region owns the part covering its own ground.
 *
 * <h2>Why this one had to be partitioned rather than guarded</h2>
 * Vanilla keeps one {@code Long2ObjectOpenHashMap} and one {@code LongAVLTreeSet} per level. Both
 * are mutated whenever an entity moves into a section that did not exist yet, which under parallel
 * region ticking means several threads restructuring one balanced tree at once. The clean-room run
 * failed on exactly that, with a null parent inside the AVL rotation.
 * <p>
 * A concurrent replacement would have worked and was rejected deliberately: this is the hottest
 * lookup in the engine — every collision test, every targeting scan — and putting a shared
 * structure there would concede the lock-free property the whole design rests on. Splitting it
 * removes the sharing instead of arbitrating it.
 *
 * <h2>The visibility consequence</h2>
 * A query answers from the slices the caller owns. Because neighbouring sections are guaranteed to
 * share a region, everything within at least 128 blocks of an entity is in its own slice and stays
 * visible. Past that, a region no longer sees entities in another region — the same property Folia
 * has, and the accepted cost of never touching state you do not own.
 *
 * @param <S> the section type stored
 */
public final class RegionSectionIndex<S> {
    /**
     * One region's share of the index. Both structures are vanilla's, only smaller.
     */
    public static final class Slice<S> {
        public final Long2ObjectOpenHashMap<S> sections = new Long2ObjectOpenHashMap<>();
        public final LongSortedSet sectionIds = new LongAVLTreeSet();
    }

    private final ResourceKey<Level> dimension;

    private final RegionizedState<Slice<S>> state;

    /**
     * Used when no partition applies — client levels, and server work that runs before any region
     * exists. Keeping a fallback rather than forcing a region avoids inventing ownership for code
     * that legitimately has none.
     */
    private final Slice<S> unpartitioned = new Slice<>();

    public RegionSectionIndex(ResourceKey<Level> dimension) {
        this.dimension = dimension;
        this.state = new RegionizedState<>() {
            @Override
            protected Slice<S> create(Region region) {
                return new Slice<>();
            }

            @Override
            protected void mergeInto(Slice<S> from, Slice<S> into) {
                into.sections.putAll(from.sections);
                into.sectionIds.addAll(from.sectionIds);
                from.sections.clear();
                from.sectionIds.clear();
            }

            @Override
            protected void split(Slice<S> source, Region sourceRegion, LongFunction<Region> ownerOf) {
                LongSortedSet staying = new LongAVLTreeSet();
                LongIterator it = source.sectionIds.iterator();
                List<long[]> moves = new ArrayList<>();
                while (it.hasNext()) {
                    long key = it.nextLong();
                    Region owner = ownerOf.apply(RegionSections.fromChunk(SectionPos.x(key), SectionPos.z(key)));
                    if (owner == null || owner == sourceRegion) {
                        staying.add(key);
                    } else {
                        moves.add(new long[] { key, 0 });
                        Slice<S> target = this.get(owner);
                        target.sectionIds.add(key);
                        target.sections.put(key, source.sections.get(key));
                    }
                }

                for (long[] move : moves) {
                    source.sections.remove(move[0]);
                }

                source.sectionIds.clear();
                source.sectionIds.addAll(staying);
            }

            @Override
            protected void sectionRetired(Slice<S> value, long section) {
                // The regionizer speaks in region sections; this index is keyed by entity sections,
                // which are finer and carry a Y coordinate. One retired region section therefore
                // clears a whole column of entity sections.
                LongSortedSet doomed = new LongAVLTreeSet();
                LongIterator it = value.sectionIds.iterator();
                while (it.hasNext()) {
                    long key = it.nextLong();
                    if (RegionSections.fromChunk(SectionPos.x(key), SectionPos.z(key)) == section) {
                        doomed.add(key);
                    }
                }

                LongIterator doomedIt = doomed.iterator();
                while (doomedIt.hasNext()) {
                    long key = doomedIt.nextLong();
                    value.sectionIds.remove(key);
                    value.sections.remove(key);
                }
            }
        };
    }

    /**
     * {@return the slice owning {@code entitySectionKey}, adopting the ground if nothing claims it}
     */
    public Slice<S> sliceFor(long entitySectionKey) {
        ThreadedRegionizer regionizer = Tessera.regionizerFor(this.dimension);
        Region owner = regionizer.adopt(
                SectionPos.x(entitySectionKey), SectionPos.z(entitySectionKey), "entitySectionIndex");
        return owner == null ? this.unpartitioned : this.state.get(owner);
    }

    /**
     * {@return every slice a query from the current claim is allowed to see}
     * <p>
     * A sectioned claim sees its own and nothing else. A level-wide claim — the global phase, or
     * sequential operation — sees all of them, which is what keeps saving, unloading and the
     * pre-parallel code paths behaving exactly as before.
     */
    public List<Slice<S>> visibleSlices() {
        RegionContext context = TickThread.currentContext();
        if (context != null && !context.region().isLevelWide()) {
            return List.of(this.state.get(context.region()));
        }

        List<Slice<S>> all = new ArrayList<>();
        all.add(this.unpartitioned);
        for (Region region : Tessera.regionizerFor(this.dimension).regions()) {
            all.add(this.state.get(region));
        }

        return all;
    }

    @Nullable
    public S get(long entitySectionKey) {
        for (Slice<S> slice : this.visibleSlices()) {
            S found = slice.sections.get(entitySectionKey);
            if (found != null) {
                return found;
            }
        }

        return null;
    }

    public void remove(long entitySectionKey) {
        for (Slice<S> slice : this.visibleSlices()) {
            if (slice.sections.remove(entitySectionKey) != null) {
                slice.sectionIds.remove(entitySectionKey);
                return;
            }
        }
    }

    public int size() {
        int total = 0;
        for (Slice<S> slice : this.visibleSlices()) {
            total += slice.sectionIds.size();
        }

        return total;
    }
}
