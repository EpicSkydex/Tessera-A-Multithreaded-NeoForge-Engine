# Assimilation 2 — player tracking, and turning `seenBy` into owned state

Design for translating VMP's core concepts into the regionised engine. VMP is a Fabric mod; nothing
is loaded from it. The concepts are read out of the decompiled jar and rewritten against NeoForge.

**Status: design.** Depends on assimilation 1's inbox drain being proven — see §6.

---

## 1. The problem, in this engine's terms

`ChunkMap.TrackedEntity.seenBy` is named in `ARCHITECTURE_HANDOVER.md` §3 as the **fourth and
weakest bounded exception**:

> a plain identity `HashSet` that is safe only because the barrier keeps level-wide phases exclusive
> of region ticks. It is not in the table because nothing enforces it — if the barrier ever weakens,
> this is the first thing that breaks.

That is the whole player surface in one sentence. Entity tracking is the largest remaining piece of
the tick that no region owns and no ownership check covers, and it is level-wide by construction in
vanilla: `ChunkMap.tick()` sweeps every tracked entity against every player, every tick.

Two costs, and the second is the one that matters here:

1. **Serial.** The sweep is O(entities × players) and runs in a level-wide phase with every region
   worker parked at the barrier. On a server with many players this is the single largest block of
   the tick that parallelism cannot touch.
2. **Unowned.** `seenBy` is mutated from that sweep and read during packet broadcast. Nothing
   asserts a claim over it. It survives on a timing property nobody enforces.

---

## 2. What VMP actually does

From `vmp-fabric-mc1.21.1-0.2.0+beta.7.172-all.jar`, decompiled. The relevant classes:

| Class | What it is |
|---|---|
| `common/maps/AreaMap` | the core: an incremental index of "which watchers cover this position", with add/remove/move notifying `AreaMap.Listener` on transitions only |
| `common/chunkwatching/AreaPlayerChunkWatchingManager` | replaces the per-tick player↔chunk sweep with `AreaMap` plus a listener |
| `common/playerwatching/EntityTrackerExtension`, `EntityTrackerEntryExtension` | hangs the tracking state off the entity rather than rediscovering it |
| `mixins/entitytracker/MixinThreadedAnvilChunkStorage*` | rewires `ChunkMap`'s sweep onto the above |
| `common/networking/eventloops` | moves packet send off the tick thread |

**The one idea worth taking**: the sweep becomes an *event*. Instead of recomputing "who can see
what" every tick, `AreaMap` maintains it and calls a listener only when a watcher enters or leaves a
position's radius. Everything else in VMP follows from that.

**The one property that makes it fit this engine**: `AreaMap` is keyed by **position**. Ownership
can split anything keyed by position, because a region is an area. That is the sentence from the
taxonomy that decides this whole design — `seenBy` is currently identity-keyed and therefore stuck
shared, and `AreaMap` is the change of key that makes it ownable.

---

## 3. The translation

### 3a. `RegionizedTrackerIndex` — the `AreaMap` rewrite

New class in `serverengine/tracking/`, unpatched root source. Not a port: an `AreaMap` written
against `RegionizedState` from the start.

```java
// region-lifetime, position-keyed  ->  RegionizedState + real migration
public final class RegionizedTrackerIndex {
    // section key -> players whose view distance covers it
    private final Long2ObjectMap<Set<ServerPlayer>> watchersBySection;

    void addWatcher(ServerPlayer player, int viewDistance);
    void moveWatcher(ServerPlayer player, SectionPos from, SectionPos to);   // fires listeners on transitions only
    void removeWatcher(ServerPlayer player);

    Set<ServerPlayer> watchersOf(long section);
}
```

This is the **second** row of the taxonomy — region-lifetime, position-keyed — and it therefore owes
**real migration on merge and split**, like block events and the entity section index, not the
deliberate no-op that per-region RNG gets. A merge unions two indices; a split partitions by section
key, which is possible precisely because the key *is* the position. That is the whole argument for
doing this at all.

### 3b. `seenBy` becomes derived, not stored

Vanilla stores the set on the tracker and recomputes it by sweeping. With the index in place, a
tracked entity's viewers are `index.watchersOf(sectionOf(entity))` — an owned read, under the claim
of the region that owns the entity, on that region's thread.

`seenBy` itself keeps its declared type and stays where it is (`PatchedFieldSignatureTest`, and
mods do shadow it), but is maintained from the index rather than from a level-wide sweep. The
bounded exception in §3 of the handover then disappears — not by being enforced harder, but by the
state no longer being level-wide.

### 3c. Where the cross-region case appears, and why the inbox matters

A player standing in region A watches an entity in region B. Assimilation 1's lesson applies
directly: the sweep must not reach into B and mutate its tracker state.

- **Entity moves** → handled by B's own thread during B's tick, reading the index.
- **Player moves** → the watcher transition is owned by A, but it changes what B must send. That
  transition is posted to **B's inbox**, one message per affected region, and applied on B's thread.
- **Player joins or leaves** → a level-wide phase, no region in flight, so it is handled there.

That is the same shape as the navigation routing, and it is why this design cannot start until the
inbox is proven. Posting watcher transitions into a write-only inbox would produce a server where
players silently stop seeing each other's entities — the exact failure class of the navigation bug,
with a far more visible symptom.

### 3d. Krypton, and why it is a separate slice

Krypton is 25 classes and touches nothing but the Netty pipeline: `MinecraftCompressDecoder`/
`Encoder` (libdeflate for zlib), `MinecraftCipherDecoder`/`Encoder`, `VarintByteDecoder`,
`SplitterHandler`. No world state, no engine call site, no ownership question — it runs on event
loops that were never inside the tick.

It is therefore the **lowest-risk** assimilation available and also the one with the least effect on
MSPT: it does not make the tick shorter, it makes the sending cheaper. It becomes worth doing once
§3 has many regions producing packets in parallel and the server thread is the flush bottleneck.
Sequence it **after** VMP, and treat it as a pipeline swap rather than an engine change. VMP's own
`networking/eventloops` overlaps with it and should be evaluated as one decision, not two.

---

## 4. Order of work

1. **Index first, unused.** Build `RegionizedTrackerIndex` with its merge and split migration and
   unit-test the migration directly, before a single vanilla call site changes. Migration is the
   hard half and the half that cannot be checked by reading it.
2. **Shadow mode.** Maintain the index alongside vanilla's sweep and assert every tick that they
   agree, under a debug flag. This is the `isConsistentWith` pattern from assimilation 1, and it is
   the only way to find a missed transition before players do.
3. **Cut over** the read path once shadow mode has been clean under load.
4. **Then** parallelise the sweep, which is the actual prize.
5. **Then** Krypton.

Steps 1–3 change no behaviour and can be reverted at any point. Only step 4 is a tick-structure
change.

---

## 5. Instrumentation

- `watcher transitions applied locally / posted to an owning region / applied on arrival` — the same
  three counters as assimilation 1, for the same reason: posted without applied is the signature of
  a message that went nowhere.
- `index vs sweep disagreements` — must be zero throughout shadow mode. **Non-zero is a hard stop**,
  not a warning: a disagreement means some player is not being told about some entity.
- `tracker index migrations on merge / on split` — **both must be non-zero before the cut-over is
  believed.** A migration path that never ran is a migration path that does not work; this is the
  same rule as `posted > 0` and it is the one most likely to be skipped, because merges and splits
  need a stimulus that deliberately loads and unloads ground under load.

---

## 6. Preconditions

- **Assimilation 1's inbox drain proven under load** — `messages delivered > 0` and
  `applied > 0` in a clean-room run. §3c is built entirely on it.
- **A player-capable harness.** Everything here is about players, and the clean room has never had
  one. `0 barrier(s)` sessions in this project's history were all single-player; this needs at least
  two real clients at a region border, which is listed as untestable headless in the handover's
  known-issues section and is the honest blocker for step 3 onward.
- **VMP must not also be installed.** Same collision as Lithium's `inactive_navigations`: two
  implementations maintaining two ideas of who can see what. The boot guard already carries the
  mechanism for saying so — VMP's entry gains an `overrideRequirement` when this lands.
