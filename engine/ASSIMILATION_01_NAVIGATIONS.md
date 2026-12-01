# Assimilation 1 — active navigations, and the cross-region recompute

Design for porting Lithium's `entity.inactive_navigations` into the regionised engine. Written to be
implemented directly; every claim about vanilla is quoted from `projects/neoforge/src/main/java`.

**Status: design, not implemented.** One decision is genuinely open (§7) and it changes how much
patched vanilla code is touched.

---

## 1. What vanilla does

`ServerLevel.sendBlockUpdated` (line 1094), reached from the patched `Level.setBlock` (line 232):

```java
if (this.isUpdatingNavigations) {
    Util.logAndPauseIfInIde("recursive call to sendBlockUpdated", ...);
}
this.getChunkSource().blockChanged(pos);
this.pathTypesByPosCache.invalidate(pos);
VoxelShape after  = newState.getCollisionShape(this, pos);
VoxelShape before = oldState.getCollisionShape(this, pos);
if (Shapes.joinIsNotEmpty(after, before, BooleanOp.NOT_SAME)) {
    List<PathNavigation> list = new ObjectArrayList<>();

    for (Mob mob : this.navigatingMobs) {              // <-- every mob in the level
        PathNavigation nav = mob.getNavigation();
        if (nav.shouldRecomputePath(pos)) {
            list.add(nav);
        }
    }

    try {
        this.isUpdatingNavigations = true;
        for (PathNavigation nav : list) {
            nav.recomputePath();                       // <-- mutates the mob's path
        }
    } finally {
        this.isUpdatingNavigations = false;
    }
}
```

`navigatingMobs` holds **every mob in the level** — `EntityCallbacks.onTrackingStart` adds any
`Mob` unconditionally (line 1807). So this loop is O(mobs in level) on every block write whose
collision shape changed.

`PathNavigation.shouldRecomputePath` (line 385) reads `this.path`, `this.hasDelayedRecomputation`
and **`this.mob.getX()/getY()/getZ()`**.

`PathNavigation.recomputePath` (line 82) is the important one:

```java
if (this.level.getGameTime() - this.timeLastRecompute > 20L) {
    if (this.targetPos != null) {
        this.path = null;
        this.path = this.createPath(this.targetPos, this.reachRange);
        this.timeLastRecompute = this.level.getGameTime();
        this.hasDelayedRecomputation = false;
    }
} else {
    this.hasDelayedRecomputation = true;              // do it on the mob's own next tick
}
```

**Vanilla already has a deferral mechanism, and it already fires on the mob's own tick**
(`PathNavigation.tick`, line 203: `if (this.hasDelayedRecomputation) this.recomputePath();`). That
matters for §4 — the asynchronous version is not inventing new semantics, it is reusing the ones
vanilla uses whenever two recomputes land within 20 ticks.

---

## 2. Why this is the right first assimilation

It is the only candidate examined that **closes an ownership hole instead of opening one.** Three
defects, all live today under `parallel=true`:

**(a) Cross-region mutation on the tick path.** `recomputePath()` is called from whichever region
worker wrote the block, on mobs owned by *any* region in the level. It nulls and reassigns
`this.path`, writes `timeLastRecompute` and `hasDelayedRecomputation`, and `createPath` walks the
world around the *mob*, not around the block that changed — so a worker holding region A's claim
reads region B's ground and writes region B's entity state. This is the single largest unaudited
write in the engine.

**(b) Cross-region read in the filter.** `shouldRecomputePath` reads `this.mob.getX/Y/Z()` for every
mob in the level while those mobs are being ticked by their own regions. Torn `double` reads are not
possible on any JVM in practice, but the values are unsynchronised and can be half a tick stale.

**(c) `isUpdatingNavigations` is level-wide and parallel-hostile.** It is a single `volatile boolean`
on `ServerLevel`, written by every worker that calls `sendBlockUpdated`. With two regions writing
blocks in the same tick, worker A sets it true and worker B clears it, so:

- the recursion guard at line 1095 fires spuriously, and
- the guards in `EntityCallbacks.onTrackingStart`/`onTrackingEnd` (lines 1800, 1830) fire spuriously.

Both call `Util.logAndPauseIfInIde`, which **pauses the game in a development IDE**. This is a
pre-existing defect independent of the optimisation and should be fixed in the same slice.

And it is cheap to justify on performance alone: the iterated set goes from *every mob in the level*
to *every mob currently following a path*, which on a populated server is a small fraction.

---

## 3. State classification

Per the taxonomy in `ARCHITECTURE_HANDOVER.md` §1:

| State | Nature | Mechanism |
|---|---|---|
| `navigatingMobs` | identity-keyed, level-wide | **already** `ConcurrentHashMap.newKeySet()` (Slice 14.5) — unchanged |
| `activeNavigations` (new) | identity-keyed, level-wide | stays shared, `ConcurrentHashMap.newKeySet()` |
| `isUpdatingNavigations` | **tick-local** (false between calls) | per-thread `RegionizedData<MutableBoolean>` |

`activeNavigations` is identity-keyed for exactly the reason the handover gives for `EntityLookup`:
`sendBlockUpdated` must answer for the whole level from any thread, so a region-bounded set would be
wrong rather than narrower. It is not partitioned; it is made lock-free. This is the taxonomy's
existing row, not a new mechanism.

`isUpdatingNavigations` is the textbook tick-local case — empty (false) between calls, immune to
merge and split. `RegionizedData` already exists for it and `Level.serverEngineNeighborUpdaters` is
the precedent.

---

## 4. The design

### 4a. `net.neoforged.neoforge.serverengine.ai.ActiveNavigations`

Unpatched root source, so it costs nothing on an upstream rebase.

```java
public final class ActiveNavigations {
    private static final Map<ResourceKey<Level>, ActiveNavigations> BY_LEVEL = new ConcurrentHashMap<>();

    /** Identity set: PathNavigation does not override equals/hashCode. */
    private final Set<PathNavigation> active = ConcurrentHashMap.newKeySet();

    public static ActiveNavigations of(ServerLevel level);

    /** Called when a navigation gains a path. */
    public void activate(PathNavigation navigation);

    /** Called when a navigation loses its path, or its mob stops being tracked. */
    public void deactivate(PathNavigation navigation);

    /**
     * The vanilla filter, run only over navigations that have a path, and split by owner.
     * Locally-owned navigations are returned; foreign ones are posted to their region's inbox.
     */
    public List<PathNavigation> collectLocalAndPostForeign(ServerLevel level, BlockPos changed);

    /** Ported from Lithium: the active set must agree with navigatingMobs. */
    public boolean isConsistentWith(Set<Mob> navigatingMobs);
}
```

### 4b. Routing

```
for each navigation n in active:
    owner = regionizer.adopt(chunkX(n.mob), chunkZ(n.mob))     // never null
    if currentClaim covers owner:  local.add(n)
    else:                          foreign.computeIfAbsent(owner).add(n)

for each (region, navigations) in foreign:
    region.inbox().post(() -> {
        for (n : navigations)
            if (n.shouldRecomputePath(changed)) n.recomputePath();
    });

return local;      // the vanilla loop then runs over exactly this, unchanged
```

The inbox message runs at the start of the destination region's next tick, after that region has
taken its claim and before it does any of its own work — so the recompute happens under the owner's
claim, on the owner's thread, exactly like any other cross-region interaction in this engine.

### 4c. The call sites

Rule 1 from `handover_context.md` §1 applies throughout: **the vanilla loop stays verbatim and in
place; only the collection it iterates changes.** Lithium's `@Redirect` on
`shouldTickBlocksAt` inside `Level.tickBlockEntities` is the cautionary tale.

**`ServerLevel.sendBlockUpdated`** — one line changes:

```java
-            for (Mob mob : this.navigatingMobs) {
-                PathNavigation pathnavigation = mob.getNavigation();
+            for (PathNavigation pathnavigation : net.neoforged.neoforge.serverengine.ai.ActiveNavigations
+                    .of(this).collectLocalAndPostForeign(this, p_8755_)) {
                 if (pathnavigation.shouldRecomputePath(p_8755_)) {
                     list.add(pathnavigation);
                 }
             }
```

The `shouldRecomputePath`/`list.add` body is untouched, so any mixin attached to those INVOKEs
survives. The `mob.getNavigation()` call disappears from this loop, which is a compatibility surface
change and is the one line to check against the mod set before merging.

**`ServerLevel.isUpdatingNavigations`** — the field keeps its declared type and its name (a mod may
`@Shadow` it; `PatchedFieldSignatureTest` enforces this). The three *reads* route through the
per-thread instance instead:

```java
-        if (this.isUpdatingNavigations) {
+        if (net.neoforged.neoforge.serverengine.ai.ActiveNavigations.isUpdatingNavigations(this)) {
```

**`PathNavigation`** — three additive calls, one after each of the three sites that assign
`this.path` (lines 85–86, 172–176, 329). Additive `INVOKE`s only; nothing moves:

```java
             this.path = this.createPath(this.targetPos, this.reachRange);
+            net.neoforged.neoforge.serverengine.ai.ActiveNavigations.pathChanged(this); // Neo: server engine
```

**`ServerLevel.EntityCallbacks`** — `onTrackingEnd` must also `deactivate`, or a despawning mob
leaks its navigation into the active set forever.

---

## 5. Bounded exception, stated out loud

**The filter still reads another region's mob position.** `shouldRecomputePath` reads
`mob.getX/Y/Z()` for navigations this thread does not own, in order to decide whether they are worth
posting. Partitioning that read away needs the active set bucketed by chunk section and maintained
across entity movement — which is region-lifetime, position-keyed state with real migration on merge
and split (§7).

It is bounded and it is not new: vanilla performs the same read over a strictly larger set. The
consequence of reading a stale position is that a recompute is scheduled or skipped that vanilla
would have skipped or scheduled — the same class of imprecision as a mob reacting one tick late. No
write is involved. This belongs in `ARCHITECTURE_HANDOVER.md` §3 as a fourth entry, counted, not
hidden.

---

## 6. Instrumentation and acceptance

Following the project's rule that every counter exists because a null result was once misread:

- `navigations active / registered` — if `active` ever approaches `navigatingMobs.size()`, the
  optimisation is inert and the run measured nothing.
- `recomputes local / posted to an inbox` — **posted must be non-zero in a parallel run**, or the
  cross-region path never executed and nothing about it was tested. This is the positive control.
- `navigation set inconsistencies` — from `isConsistentWith`, sampled, must stay at zero.

**Acceptance:**

1. JUnit: activate/deactivate maintains the set; a foreign navigation is posted and never recomputed
   inline; a local one is recomputed inline and never posted; `onTrackingEnd` removes it. Each test
   checked red against the current behaviour first.
2. Clean room, `parallel=true`, `ownership=STRICT`: 0 violations, and `posted > 0`.
3. Modpack: the same, plus no new failed injections. Lithium must have
   `mixin.entity.inactive_navigations=false` set — two implementations of this competing for the
   same set is a correctness problem, not a performance one, and the boot guard should learn to say
   so by name.
4. `javap -c` on the deployed `ServerLevel` to confirm the new call site is in the bytecode, and a
   `ProtectedCallSite` entry added to the companion mod so a future optimizer cannot delete it
   silently.

**Stimulus:** the two-area recipe from `modpack-load-test-harness.md` — two forceloaded areas >256
blocks apart, herds in both, then `/fill` churn in one of them. The block churn drives
`sendBlockUpdated`; the herds in the *other* area are what make `posted` non-zero. One area measures
nothing here, for the same reason it measured no barriers.

---

## 7. The open decision

**How the active set is routed to regions.**

- **(A) Flat set, partition on the fly** — as written above. Simple, no new region-lifetime state,
  no migration obligation. Costs one `adopt()` and one foreign position read per active navigation
  per block update, and carries the §5 bounded exception.
- **(B) Bucketed by chunk section** — `Long2ObjectMap<Set<PathNavigation>>` maintained as mobs cross
  section boundaries. Removes the foreign read entirely and makes routing O(regions) instead of
  O(active). But it is region-lifetime, position-keyed state, so it owes real migration on merge and
  split, and it needs a hook into entity section movement (Lithium has one —
  `util.entity_movement_tracking` — and we would be assimilating that too).

**Recommendation: (A) first.** It is the smaller diff, it closes defects (a) and (c) — the two that
involve writes — and it produces the counters that would tell us whether (B) is worth its migration
obligation. Going straight to (B) means paying the harder half of the taxonomy for a read that is
already benign in vanilla.
