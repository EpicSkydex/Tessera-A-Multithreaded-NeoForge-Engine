/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.region;

import com.mojang.logging.LogUtils;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.slf4j.Logger;

/**
 * The mailbox through which a region receives work from outside itself.
 * <p>
 * This is the only sanctioned way for one region to affect another. A region never calls into a
 * foreign region synchronously and never waits on one — it posts a message and moves on. That
 * restriction is what makes the engine deadlock-free by construction rather than by careful
 * lock ordering: with no synchronous cross-region call there is no wait-for edge, and with no
 * wait-for edge there can be no cycle.
 * <p>
 * Many producers, one consumer. Any thread may {@link #post}; only the thread that owns the region
 * may {@link #drain}, and it does so at a single defined point — the start of the region's tick,
 * before any of its own work. Messages therefore observe the region in a consistent state, never
 * halfway through a tick.
 */
public final class RegionInbox {
    private static final Logger LOGGER = LogUtils.getLogger();

    /**
     * Upper bound on messages processed per drain.
     * <p>
     * A message is allowed to post further messages, including back to this same region. Without a
     * ceiling, a pair of regions bouncing work at each other could keep one tick running forever;
     * the tick would never end and the region would look hung rather than slow. Anything left over
     * is simply processed next tick — the queue is not lost, only deferred.
     */
    private static final int MAX_PER_DRAIN = 4096;

    private final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();

    /**
     * Posts a message to be run on the owning region's thread. Safe to call from any thread.
     */
    public void post(Runnable message) {
        this.queue.add(message);
    }

    public boolean isEmpty() {
        return this.queue.isEmpty();
    }

    /**
     * Moves all pending messages into {@code target}, preserving their order.
     * <p>
     * Used when regions merge. It is safe precisely because a merge only ever produces a region
     * that owns a superset of what the absorbed one did: every message that was valid to run under
     * the old owner is still valid under the new one. The reverse — a split — cannot redistribute
     * messages this way, since an opaque message carries no indication of which half it belongs to;
     * the regionizer therefore refuses to split a region until its inbox has drained.
     */
    void transferTo(RegionInbox target) {
        Runnable message;
        while ((message = this.queue.poll()) != null) {
            target.queue.add(message);
        }
    }

    /**
     * Runs pending messages on the calling thread. Must only be called by the region's owner.
     *
     * @return how many messages were processed
     */
    public int drain(Region region) {
        int processed = 0;
        Runnable message;
        while (processed < MAX_PER_DRAIN && (message = this.queue.poll()) != null) {
            processed++;
            try {
                message.run();
            } catch (Throwable t) {
                // One bad message must not cost the region the rest of its mail, but it is a defect
                // and is reported as one. This is deliberately not the blanket catch-and-continue
                // that turns races into silent corruption: the message is already isolated from
                // region state by having run to completion or not at all.
                LOGGER.error("[Tessera] Inbox message failed in {}", region, t);
            }
        }

        if (processed == MAX_PER_DRAIN && !this.queue.isEmpty()) {
            LOGGER.warn("[Tessera] {} hit the per-tick inbox budget of {}; remaining messages deferred to the next tick",
                    region, MAX_PER_DRAIN);
        }

        return processed;
    }
}
