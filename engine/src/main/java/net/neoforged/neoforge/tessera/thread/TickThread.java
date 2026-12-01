/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.thread;

import java.util.Objects;
import net.neoforged.neoforge.tessera.region.Region;
import org.jetbrains.annotations.Nullable;

/**
 * A thread that is allowed to own regions and therefore to touch world state.
 * <p>
 * The type itself is the credential. A thread either <i>is</i> a {@code TickThread} holding the
 * region that covers the state being accessed, or it is not permitted to touch that state — there
 * is no way for a thread to declare itself safe. That distinction is the reason ownership is
 * modelled here rather than in a {@code ThreadLocal}: a thread-local flag is set by whoever is
 * running, so any code path that forgot to set it, or any foreign pool that never knew about it,
 * silently reads as "not a worker" and slips past every check. Ownership carried by the thread's
 * own type cannot be forged, cannot be forgotten, and costs one {@code instanceof} to verify.
 * <p>
 * {@link #context} is read and written exclusively by the thread it belongs to, so it needs no
 * synchronization: every check performed on the tick path is a thread reading its own field.
 * Reading another thread's context is permissible for diagnostics only, and may observe a stale
 * value.
 */
public class TickThread extends Thread {
    @Nullable
    private RegionContext context;

    /**
     * Whether this thread is a pooled region worker rather than the server thread.
     * <p>
     * Deliberately <i>not</i> a safety property — ownership is, and both kinds of thread hold claims
     * the same way. This exists so telemetry can tell the two apart, which the claim cannot: the
     * server thread also holds a sectioned claim while it ticks regions sequentially, so
     * "narrowed claim" and "running on a worker" are different questions with the same answer most
     * of the time and different answers exactly when it matters.
     */
    private final boolean worker;

    public TickThread(@Nullable ThreadGroup group, Runnable target, String name) {
        this(group, target, name, false);
    }

    public TickThread(Runnable target, String name) {
        this(null, target, name, false);
    }

    public TickThread(@Nullable ThreadGroup group, Runnable target, String name, boolean worker) {
        super(group, target, name);
        this.worker = worker;
    }

    /**
     * {@return whether the calling thread is permitted to own regions at all}
     */
    public static boolean isTickThread() {
        return Thread.currentThread() instanceof TickThread;
    }

    /**
     * {@return whether the calling thread is a pooled region worker}
     */
    public static boolean isWorker() {
        return Thread.currentThread() instanceof TickThread thread && thread.worker;
    }

    /**
     * {@return the region ownership held by the calling thread, or {@code null} if it holds none}
     */
    @Nullable
    public static RegionContext currentContext() {
        return Thread.currentThread() instanceof TickThread thread ? thread.context : null;
    }

    /**
     * Takes ownership of {@code region} on the calling thread, narrowing the current claim if one
     * is already held.
     * <p>
     * Entry is permitted when the thread holds nothing, or when the region it already holds
     * {@linkplain Region#contains contains} the new one. Narrowing is safe because the thread
     * already owned everything the narrower region covers. A claim that is not contained is
     * rejected: it would mean the thread believes it holds two disjoint exclusive claims at once,
     * which is precisely the state this model exists to make impossible.
     * <p>
     * Always pair with {@link #exitRegion()} in a {@code finally} block.
     *
     * @throws IllegalStateException if the calling thread is not a {@code TickThread}, or the new
     *                               region is not contained in the one already held
     */
    public static RegionContext enterRegion(Region region) {
        Objects.requireNonNull(region, "region");
        if (!(Thread.currentThread() instanceof TickThread thread)) {
            throw new IllegalStateException(
                    "Thread '" + Thread.currentThread().getName() + "' is not a TickThread and cannot own " + region);
        }

        RegionContext current = thread.context;
        if (current != null && !current.region().contains(region)) {
            throw new IllegalStateException(
                    "Thread '" + thread.getName() + "' holds " + current.region()
                            + ", which does not contain " + region + " — that would be two disjoint claims at once");
        }

        RegionContext entered = new RegionContext(region, current);
        thread.context = entered;
        return entered;
    }

    /**
     * Releases the region ownership held by the calling thread, restoring the broader claim it was
     * narrowed from, if any.
     *
     * @throws IllegalStateException if the calling thread is not a {@code TickThread} or holds no
     *                               ownership to release
     */
    public static void exitRegion() {
        if (!(Thread.currentThread() instanceof TickThread thread)) {
            throw new IllegalStateException(
                    "Thread '" + Thread.currentThread().getName() + "' is not a TickThread and holds no region");
        }

        RegionContext current = thread.context;
        if (current == null) {
            throw new IllegalStateException("Thread '" + thread.getName() + "' holds no region to release");
        }

        thread.context = current.parent();

        // Anything this thread cached while it owned that region is now unattributable: pooled
        // threads outlive the region they were lent to, and a chunk cached under a claim this
        // thread no longer holds is precisely the stale read that makes a concurrency defect
        // present itself as world corruption somewhere unrelated.
        net.neoforged.neoforge.tessera.tick.OwnedChunkCache.clear();
    }
}
