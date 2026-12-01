/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera;

/**
 * Thrown when world state is accessed from a thread that does not own the region covering it.
 * <p>
 * This is deliberately an unchecked, fail-fast error rather than something callers are expected to
 * recover from. A violation means two threads can reach the same mutable state, and the damage
 * from continuing is unbounded and arbitrarily far removed from its cause — a corrupted hash map
 * surfaces ticks later, somewhere unrelated. Surfacing it at the offending call site, with the
 * stack that produced it, is the entire point.
 */
public class OwnershipViolationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public OwnershipViolationException(String message) {
        super(message);
    }
}
