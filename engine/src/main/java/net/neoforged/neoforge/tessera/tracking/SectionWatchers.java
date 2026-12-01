/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.tracking;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.Collections;
import java.util.Set;

/**
 * One region's share of the watcher index: which watchers cover which sections.
 *
 * <h2>Why this is free of Minecraft types</h2>
 * This is the half of the tracker rewrite that has to be right, and the half that cannot be checked
 * by reading it — a lost entry during a split is a player who silently stops being told about
 * entities in half the world. Keeping it generic means the migration can be driven directly from a
 * test with {@code String} watchers and real regions, instead of needing a world, a server and two
 * connected clients. The typed facade is {@link RegionizedTrackerIndex}.
 *
 * <h2>Both directions, and why</h2>
 * {@code bySection} answers "who watches here", which is what the tracker asks. {@code byWatcher}
 * answers "where does this watcher watch", which is what bringing a watcher's coverage up to date
 * needs — and it is kept here rather than by the caller because a caller that keeps its own copy has
 * to keep it in step, and that is a second source of truth. One such copy already existed, in
 * {@code TrackerShadow}, and it produced two separate defects on ATM10 within an hour of each other:
 * a section the copy did not know about could never be removed, and the write that would have taught
 * it happened from a region worker into a plain {@code HashMap}.
 * <p>
 * Both maps are maintained by the same mutators, so they cannot disagree without one of the six
 * methods below being wrong — and every one of those is driven from a test through the regionizer
 * rather than called directly.
 *
 * <h2>Identity, not equality</h2>
 * Watchers are held in an identity-ish set: {@code ServerPlayer} does not override
 * {@code equals}/{@code hashCode}, so the default identity semantics are what the real instantiation
 * gets, and the tests use distinct {@code String} instances rather than interned literals where that
 * distinction matters. {@code byWatcher} uses the same equality as {@code bySection}, deliberately:
 * two structures keyed on watchers that disagreed about what "the same watcher" means would be a
 * subtler version of the very bug this reverse map exists to remove.
 *
 * <h2>Threading</h2>
 * None of its own. A section belongs to exactly one region, so a region's payload is touched only by
 * the thread holding that region's claim; migration runs from the regionizer in the level-wide
 * phase, where nothing is ticking. Both are ownership guarantees rather than locks, which is the
 * whole point of putting this state behind a position key in the first place.
 */
public final class SectionWatchers<W> {
    private final Long2ObjectMap<Set<W>> bySection = new Long2ObjectOpenHashMap<>();

    /** The reverse of {@link #bySection}: where each watcher watches. See the class documentation. */
    private final Object2ObjectMap<W, LongSet> byWatcher = new Object2ObjectOpenHashMap<>();

    /**
     * Adds {@code watcher} to {@code section}.
     *
     * @return whether it was not already there
     */
    public boolean add(long section, W watcher) {
        if (!this.bySection.computeIfAbsent(section, key -> new ObjectOpenHashSet<>()).add(watcher)) {
            return false;
        }
        this.byWatcher.computeIfAbsent(watcher, key -> new LongOpenHashSet()).add(section);
        return true;
    }

    /**
     * Removes {@code watcher} from {@code section}, dropping the section entirely once empty.
     * <p>
     * The drop matters: without it a server that has had a player everywhere keeps an empty set per
     * section forever, and {@link #sections()} — which migration iterates — grows without bound.
     *
     * @return whether it was there
     */
    public boolean remove(long section, W watcher) {
        Set<W> watchers = this.bySection.get(section);
        if (watchers == null || !watchers.remove(watcher)) {
            return false;
        }

        if (watchers.isEmpty()) {
            this.bySection.remove(section);
        }
        this.forget(watcher, section);
        return true;
    }

    /** {@return the watchers covering {@code section}; empty rather than null} */
    public Set<W> watchersOf(long section) {
        Set<W> watchers = this.bySection.get(section);
        return watchers == null ? Set.of() : Collections.unmodifiableSet(watchers);
    }

    /**
     * {@return the sections {@code watcher} covers in this payload; empty rather than null}
     * <p>
     * A copy, because every caller is about to remove from what it is iterating.
     */
    public LongSet sectionsOf(W watcher) {
        LongSet sections = this.byWatcher.get(watcher);
        return sections == null ? LongSet.of() : new LongOpenHashSet(sections);
    }

    /** {@return every section this payload holds watchers for} */
    public LongSet sections() {
        return new LongOpenHashSet(this.bySection.keySet());
    }

    /** {@return how many sections have at least one watcher} */
    public int sectionCount() {
        return this.bySection.size();
    }

    /** {@return whether any section holds a watcher} */
    public boolean isEmpty() {
        return this.bySection.isEmpty();
    }

    /** Drops everything held for {@code section}. */
    public void retire(long section) {
        Set<W> watchers = this.bySection.remove(section);
        if (watchers == null) {
            return;
        }
        for (W watcher : watchers) {
            this.forget(watcher, section);
        }
    }

    /**
     * Folds {@code other} into this payload, for a merge.
     * <p>
     * Keys cannot collide: a section belongs to exactly one region, so the two payloads are disjoint
     * by construction. The union is nevertheless written as a union rather than a {@code putAll} —
     * if that invariant is ever broken elsewhere, silently discarding one side's watchers is a
     * player who stops seeing half a chunk, and merging the sets is both correct and cheap.
     */
    public void mergeFrom(SectionWatchers<W> other) {
        for (Long2ObjectMap.Entry<Set<W>> entry : other.bySection.long2ObjectEntrySet()) {
            Set<W> mine = this.bySection.get(entry.getLongKey());
            if (mine == null) {
                this.bySection.put(entry.getLongKey(), entry.getValue());
            } else {
                mine.addAll(entry.getValue());
            }
        }

        for (Object2ObjectMap.Entry<W, LongSet> entry : other.byWatcher.object2ObjectEntrySet()) {
            this.byWatcher.computeIfAbsent(entry.getKey(), key -> new LongOpenHashSet()).addAll(entry.getValue());
        }

        other.bySection.clear();
        other.byWatcher.clear();
    }

    /**
     * Moves everything held for {@code section} into {@code target}.
     * <p>
     * Used by a split, once the regionizer has already decided that {@code section} now belongs
     * elsewhere.
     *
     * @return whether anything was held for that section
     */
    public boolean moveSectionTo(long section, SectionWatchers<W> target) {
        Set<W> watchers = this.bySection.remove(section);
        if (watchers == null) {
            return false;
        }

        for (W watcher : watchers) {
            this.forget(watcher, section);
            target.byWatcher.computeIfAbsent(watcher, key -> new LongOpenHashSet()).add(section);
        }

        Set<W> existing = target.bySection.get(section);
        if (existing == null) {
            target.bySection.put(section, watchers);
        } else {
            existing.addAll(watchers);
        }
        return true;
    }

    /**
     * {@return whether the two directions agree; for tests and assertions}
     * <p>
     * Not called in production. It exists because the reverse map is only worth having if it cannot
     * drift, and "cannot drift" is a claim a test should be able to check directly rather than infer
     * from six methods each looking correct on its own.
     */
    public boolean consistent() {
        return this.inconsistency() == null;
    }

    /** {@return what disagrees between the two directions, or null when they agree} */
    public String inconsistency() {
        int forward = 0;
        for (Long2ObjectMap.Entry<Set<W>> entry : this.bySection.long2ObjectEntrySet()) {
            if (entry.getValue().isEmpty()) {
                return "bySection[" + entry.getLongKey() + "] is an empty set that was not dropped";
            }
            for (W watcher : entry.getValue()) {
                LongSet sections = this.byWatcher.get(watcher);
                if (sections == null || !sections.contains(entry.getLongKey())) {
                    return "bySection[" + entry.getLongKey() + "] holds " + watcher
                            + " but byWatcher does not: " + sections;
                }
            }
            forward += entry.getValue().size();
        }

        int reverse = 0;
        for (Object2ObjectMap.Entry<W, LongSet> entry : this.byWatcher.object2ObjectEntrySet()) {
            if (entry.getValue().isEmpty()) {
                return "byWatcher[" + entry.getKey() + "] is an empty set that was not dropped";
            }
            for (LongIterator iterator = entry.getValue().iterator(); iterator.hasNext();) {
                long section = iterator.nextLong();
                if (!this.watchersOf(section).contains(entry.getKey())) {
                    return "byWatcher[" + entry.getKey() + "] claims section " + section
                            + " but bySection there holds " + this.watchersOf(section);
                }
            }
            reverse += entry.getValue().size();
        }

        return forward == reverse ? null : "forward " + forward + " pairs, reverse " + reverse;
    }

    /** Drops one section from a watcher's reverse entry, dropping the entry once empty. */
    private void forget(W watcher, long section) {
        LongSet sections = this.byWatcher.get(watcher);
        if (sections == null) {
            return;
        }
        sections.remove(section);
        if (sections.isEmpty()) {
            this.byWatcher.remove(watcher);
        }
    }
}
