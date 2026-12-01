# Tessera — handover for Phase 3

Written for whoever picks this up next. Facts and measurements; where something is unproven it says
so. The architecture is in [ARCHITECTURE_HANDOVER.md](ARCHITECTURE_HANDOVER.md), build detail in
[handover_context.md](handover_context.md), mod-author guidance in [COMPATIBILITY.md](COMPATIBILITY.md).
This document is what changed since those, and what to do next. For what Tessera *is* — the design,
the guarantees, and an honest account of what is measured and what is not — see [TESSERA.md](TESSERA.md).

---

## 0. Read this first

**The engine is called Tessera.** Author: EpicSkydex. Everything the older documents call
`ServerEngine` is now:

| Was | Is |
|---|---|
| `net.neoforged.neoforge.serverengine` | `net.neoforged.neoforge.tessera` |
| class `ServerEngine` | class `Tessera` |
| `-Dneoforge.serverengine.*` | `-Dneoforge.tessera.*` |
| log prefix `[ServerEngine]` | `[Tessera]` |
| threads `serverengine-region-N` | `tessera-region-N` |
| `/asyncengine` | `/tessera`, with `/tessera monitor` as the live HUD |

111 files, zero residual references, verified by the bytecode verifier reporting
`13 call site(s) intact` after the rename.

**Current build: 21.1.313-server-engine-stage-0.** Fork `253d7c71d`, companion mod `f4d0752`.

**Both repositories now have an off-machine copy**, which until 2026-08-06 they did not:

| | |
|---|---|
| Fork | `github.com/EpicSkydex/Tessera-NeoForge-1.21.1`, branch `server-engine/stage-0` |
| Companion | `github.com/EpicSkydex/Tessera-Companion-1.21.1`, branch **`claude/tessera-phase-3-onboarding-158143`** |

The companion's `server-engine/stage-0` branch is **stale and does not contain the mod at all** — no
`/tessera` command, no monitor, no guard, no verifier. The work is on the `claude/...` branch named
above, which is the same worktree `sync_test_env.bat` hardcodes. Both repositories carry a
`post-commit` hook that pushes automatically; hooks are not versioned, so a fresh clone has none.

---

## 1. THE RULE THAT MATTERS MOST

> ## Never change or remove a vanilla `INVOKE` instruction inside a method body.
>
> The compatibility surface is **not** the method signature. It is the calls inside the method.
> Mods attach to instructions, not to meaning.

This has now cost this project twice, and the second time was after it was already written down in
bold in the handover.

**The incident (2026-07-30, ATM10, 470 mods).** The navigation assimilation replaced

```java
for (Mob mob : this.navigatingMobs) {          // INVOKEINTERFACE java/util/Set.iterator
    PathNavigation nav = mob.getNavigation();  // INVOKEVIRTUAL Mob.getNavigation
```

with a loop over a `List<PathNavigation>`. Both instructions stopped existing. Immersive Engineering
ships:

```java
@Inject(method = "sendBlockUpdated",
        at = @At(value = "INVOKE", target = "Ljava/util/Set;iterator()Ljava/util/Iterator;"))
public void wireBlockCallback(...)
```

Its wire-update callback is bolted to vanilla's iteration over `navigatingMobs`. Result:
`failed injection check, (0/1) succeeded. Scanned 0 target(s).` — dead at class load, before a
single tick.

**What to do instead.** Change only the *collection* a loop iterates, keeping its declared type and
the calls in its body. `collectLocalAndPostForeign` returns `Set<Mob>` for exactly this reason, and
the loop still calls `getNavigation()` itself.

**The verifier now enforces this.** `ProtectedCallSite` used to protect only Tessera's own calls —
which is why it could not have caught this, since nothing of ours went missing. It now also protects
**vanilla instructions other mods inject on**: `Set.iterator()` and `Mob.getNavigation()` inside
`ServerLevel.sendBlockUpdated`. Restructuring that loop again fails at boot instead of in someone's
modpack. **When you assimilate something, add the vanilla instructions you are near to that list
before you touch the loop.**

---

## 2. The inbox drain — existential, was broken, now proven

`RegionInbox` was **only ever drained for level-wide regions**. `Tessera.enterLevelRegion` drains
`regionFor(dimension)`; `RegionTickLoop` took a sectioned region's claim and never looked at its
mail. **Sectioned region inboxes were write-only.** `EntityTransfer` escaped this only by accident —
it addresses the level region.

Measured before the fix: **1 023 655 recomputes posted over 232 050 messages, 0 delivered**, every
one discarded when the region retired. Nothing failed. The posting counter looked like success.

The quieter half: the regionizer refuses to split a region whose inbox has not drained, because a
message carries no indication of which half it belongs to. An inbox that never drains therefore
**blocks every split of that region for the life of the server** — the same run reported 11 deferred
splits and 0 performed.

`Tessera.recordInboxDrain(region)` now runs at the four points where a region takes its claim for
bulk work: both entity paths in `Buckets.run`, both `Bucket.enter` paths. **Proven:
276 250 posted, 276 250 delivered**, deferred splits 11 → 0.

**Anything that uses a sectioned region's inbox depends on this.** If you add a feature that posts
cross-region work, pair a `posted` counter with an `applied` counter and check the ratio. That is
the only reason this was found.

---

## 3. Assimilation 1 — active navigations (done, shipped)

Lithium's `entity.inactive_navigations`, rewritten. Option A: flat lock-free set, routing
partitioned on the fly.

- `ActiveNavigations` (`tessera/ai/`), `Map<PathNavigation, Mob>` as `ConcurrentHashMap` — identity-keyed,
  level-wide, lock-free, the taxonomy's existing row.
- Four `pathChanged` hooks at the four sites in `PathNavigation` that assign `this.path`.
- `sendBlockUpdated` iterates it instead of `navigatingMobs` — **as a `Set<Mob>`, see §1**.
- `isUpdatingNavigations` is now tick-local (`RegionizedData`). It was one level-wide `volatile`
  written by every worker, so with two regions writing blocks in the same tick all three of its
  guards fired spuriously — and all three call `Util.logAndPauseIfInIde`, which pauses the game in a
  dev IDE.

**Two traps paid for, do not repeat them:**

1. **Routing reads the partition, never `adopt`.** `adopt` reaches `addSection` on a miss, and that
   *merges every region near the new section into one* — a structural change, legal only in the
   global phase. Every pre-existing `adopt` call site is on the server thread during a level-wide
   phase. Anything called from inside a region tick must use `regionAt`.
2. **The sender pre-filters before spending a message.** Measured 1 045 330 posted, **0 applied** —
   structural, not bad luck: `shouldRecomputePath` reaches about as far as the path has nodes left
   (~32 blocks) and two distinct regions are always ≥128 blocks apart. Cross-region recomputes are
   inherently rare and only really happen right after a split.

---

## 4. Assimilation 2 — VMP tracker index (steps 1 and 2 shipped, step 3 blocked on data)

**Why.** `ChunkMap.TrackedEntity.seenBy` is the weakest of the bounded exceptions in
`ARCHITECTURE_HANDOVER.md` §3: a plain identity set, level-wide, rebuilt by sweeping every tracked
entity against every player each tick, safe only because the barrier happens to keep level-wide
phases exclusive of region ticks. Nothing enforces that.

The fix is not to enforce it harder — it is to stop the state being level-wide. **Ownership can split
anything keyed by position**, so "who can see this entity" becomes "who watches the section it is
in". Design in [ASSIMILATION_02_VMP.md](ASSIMILATION_02_VMP.md).

### Step 1 — done
`RegionizedTrackerIndex` + `SectionWatchers` (`tessera/tracking/`). Region-lifetime, position-keyed,
with **real migration on merge, split and section retire**. `SectionWatchers` is free of Minecraft
types so migration can be driven from a test with `String` watchers and real regions. 12 tests, every
merge and split caused by loading/unloading chunks rather than by calling the hooks directly — that
distinction is the lesson of §2: the drain method was always correct, it was simply never reached.

### Step 2 — done
`TrackerShadow`. Vanilla stays authoritative; the index runs beside it and **the server stops on
divergence**. One feed point (`ChunkMap.applyChunkTrackingView` — the only place a tracking view
changes), one comparison per tick from `ChunkMap.tick`.

The invariant is exact, and it is not "identical": the index is keyed by **section**, vanilla tracks
by **chunk**. What is checked is

```
player P in index[S]  <=>  P's tracking view contains at least one chunk of S
```

Both directions fatal. Oracle is the tracking *view*, not `isChunkTracked` (which also excludes
chunks still queued for sending — a network transient, not a visibility fact). Sections outside the
partition are excluded and counted as `outsidePartition()`, because a view reaches past loaded ground
and the index refuses to invent partition entries.

Off unless `-Dneoforge.tessera.trackerShadow=true`.

### Step 3 — the shadow compared, and the index was wrong

**2026-07-31, ATM10, first run with `trackerShadow=true` and a real player.** The shadow stopped the
server within 400 ms of the join:

```
Tracker shadow diverged from vanilla in minecraft:overworld
  section [-38, 214] (chunks -304..-297, 1712..1719): missing EpicSkydex, surplus -
  section [-38, 215] (chunks -304..-297, 1720..1727): missing EpicSkydex, surplus -
Index migrations so far: 0 merged, 0 split move(s), 0 retired, 0 orphaned
```

`missing`, so the index lacks entries vanilla has — the direction that means a player stops being
told about entities. And `0 merged, 0 split move(s)`: **not a migration defect.** The feed path is
what failed.

**The mechanism.** `RegionizedTrackerIndex.forEachSectionAround` skips sections the partition does
not cover, which is correct — adopting from a player-moving thread is the structural change §3.1
forbids. The defect is one level up, in `TrackerShadow.onTrackingViewApplied`:

```java
shadow.sectionsByPlayer.put(player, wanted);
```

It records what was *wanted*, not what was *added*. So:

1. A player joins; `addWatcher` runs over their view.
2. Sections whose ground the partition has not adopted yet are silently skipped.
3. `sectionsByPlayer` records them as held anyway.
4. Ticks later the chunks finish loading and the partition adopts those sections.
5. `compare()` stops excluding them, and finds the index empty.

**It never heals.** The next view change diffs `wanted` against `held`; those sections are in `held`,
so `addWatcher` is never called for them again. The gap lasts as long as the player does.

This is a race between chunk loading and partition growth, which is why it strikes at **join** — the
one moment both happen at once — and why no earlier run saw it: the shadow was off.

### Step 3a — fixed, in two halves, because one is not enough

1. **`RegionizedTrackerIndex.reconcileWatcher`** replaces the difference loop in the feeder. Removal
   is still a difference — a section that dropped out was necessarily added before — but **every**
   wanted section is offered on every pass, because a section can be wanted and absent at the same
   time and a difference loop never revisits it. Costs one hash lookup per already-held section.
2. **`RegionizedState.sectionAdopted`**, the mirror of `sectionRetired`, called from
   `ThreadedRegionizer.addSection` after the section-to-region mapping is in place. The index cannot
   answer "who already watches this ground" on its own, so it is constructed with a source that can:
   in production `TrackerShadow::watchersCovering`, which asks each player's tracking view. Counted
   as `seeded()`.

Half 1 alone leaves a stationary player broken — their view never changes, so nothing re-offers
anything. Half 2 alone leaves the case where the watcher arrives after the ground. Both are needed.

`sectionAdopted` has a default no-op, unlike `sectionRetired` which is abstract. For five of the six
states "new ground is empty" is genuinely the correct migration; the watcher index is the exception
because its contents are derived from outside the region.

**Verified red then green.** Four tests in `RegionizedTrackerIndexTest`; with both halves reverted to
the pre-fix behaviour exactly the two that target them fail and the other fourteen pass. Full suite:
28 classes, 180 tests, 0 failures.

### Step 3b — the seeding half needed a third fix, and then it held

Seeding wrote into the index payload and told `sectionsByPlayer` nothing, so `reconcileWatcher`
never saw those sections and could not drop them. Ninety seconds after the `missing` case stopped
happening, its mirror image arrived:

```
section [0, 22] (chunks 0..7, 176..183): missing -, surplus <other-player>
```

`watchersCovering` now records each section it answers for. The two halves of the bookkeeping are
written by one method rather than by two that have to agree.

### Verified in the field, 2026-07-31, build 21.1.281

```
Tracker shadow minecraft:overworld:
  25341 section comparison(s) agreed, 48771 skipped outside the partition;
  index: 159 transition(s), 0 merged, 0 split move(s), 179 retired, 0 orphaned,
  81 seeded on adoption
No ownership violations across 945081 check(s).
```

**25 341 comparisons is the number that matters.** Every earlier run reported `0 section
comparison(s)`, which is why nothing was ever proven. **81 seeded on adoption** says the seeding half
was reached 81 times — 81 sections that would otherwise have been permanent holes. Zero divergences
across one join and fifteen teleports into unexplored ground and out again.

**Still zero: `merged` and `splitMoves`.** The summary says so itself — *"a migration path never ran.
Agreement proves nothing about the path that did not execute."* Driving them needs the corridor:
three adjacent sections force-loaded, the middle one removed, and the player parked **further than
the view distance from the bridge**, or their own tickets hold it loaded and it never unloads.

`merged()` and `splitMoves()` are **still zero outside unit tests** — the run never got far enough to
split anything. The split scenario in [TESSERA_VPS_DEPLOYMENT.md](TESSERA_VPS_DEPLOYMENT.md) §3 is
still owed. A corridor of three adjacent sections with the middle `/forceload remove`d is the cheap
way to drive it, but the player must park **more than the view distance away from the bridge** or
their own tickets hold it loaded and it never unloads.

---

## 4a. Spawn routing — shipped, and aimed at a narrower case than intended

`ServerLevel.addEntity` posts a spawn to the region owning its position when the calling thread's
claim does not cover it (`tessera/spawn/`, `SpawnRouter` + `RegionizedSpawns`). Both call sites are
in `ProtectedCallSite`, taking the verifier to **17**; expect `cupboard`'s head injection on
`addEntity` to show as two BYPASSED findings, which is the check reporting, not a regression.

**What prompted it was not what it covers.** The slice was built believing vanilla's `NaturalSpawner`
walked spawn packs across region borders. It cannot, and the arithmetic is worth keeping:

- Spawning happens only within 8 chunks of a player — `naturalSpawnChunkCounter` is a
  `FixedPlayerDistanceChunkTracker(8)` — and the pack loop drifts at most ~20 blocks. Reach: ~163
  blocks from the player.
- That player's own tickets load everything within the view distance, and by `MERGE_RADIUS` every
  adjacent loaded section is one region. At view distance 10 the player's region reaches 255 blocks;
  a different region cannot start before 384.

**163 against 384.** No player count and no chunkloader layout closes that gap. Three ATM10 runs
agree: 1 487 then 2 704 spawns through the call site, all local, `routed` and `unattributed` zero.

Two consequences worth not re-deriving:

1. **The real customer is a mod spawning at an arbitrary coordinate.** Ice and Fire's
   `SeaSerpentEntity.updateScale` calls `addFreshEntity` before positioning its segments, so they are
   added at (0, 0, 0) from a worker holding a region 10 000 blocks away. A mod's reach is unbounded;
   the spawner's is 163 blocks.
2. **The violations are still open, and the explanation above them was wrong.** A teleport storm on
   2026-08-02 reproduced them — 11 violations over 60 jumps — with **`unattributed` at zero and
   `unclaimed` at zero**. Both counters this document blamed stayed flat, so whatever reaches that
   assertion is not the spawn router declining to route.

   `postIfForeign` has five exits that return `false` and let the assertion run: `delivered`,
   `unclaimed`, `local`, `unattributed`, and an early return for players and client levels. **The
   last one counted nothing**, which is why the first four being zero explained nothing. It is
   counted now as `exempt`, `delivered` is on the panel, and all five are read by
   `scratchpad/teleport_storm.py`.

   The first two violations of that run arrived while `routed` was still 0, so no delivery had
   happened, and the other three counters were flat — which leaves the uncounted player exit as the
   only path that could have produced them. **That is a deduction, not a measurement.** The storm
   has since run twice more without reproducing a single violation (once with `local` +707, nearly
   four times the spawn traffic of the run that failed), so it is intermittent and the attribution
   is not yet confirmed.

   Next: drive the player exit directly with cross-dimension teleports and watch `exempt` against
   `violations`. The first attempt at that crashed the server, and **not on the engine** — the
   watchdog fired on a 300-second tick with the server thread parked in
   `ServerChunkCache.getChunk` under Mahou Tsukai's `ChunkMahouRequestPacket`, which fetches a chunk
   synchronously from a packet handler. No `tessera-region` thread appears anywhere in the dump.
   Teleporting into ungenerated nether 31 000 blocks out every four seconds is simply harder than
   that modpack can serve; use somewhere pre-generated, or a longer pause.

**Do not try to provoke `routed` with a forceload corridor.** It cannot work, for the reason above.

---

## 4b. The partition only ever grew — found 2026-08-01, fixed

**The defect.** `ThreadedRegionizer.removeChunk` was reached only from `ChunkEvent.Unload`, and that
event does not arrive on ATM10. Measured with counters added for the purpose:

```
sections 105 added, 0 removed, 2746 live chunk(s) | 0 chunk release(s) announced
```

Not one section left the partition in a whole run. The live-chunk count rose by 48 when ground
loaded and fell by zero when it went away.

**Why it mattered more than it looked.** A partition that only grows produces no error — it leaks
every section a server has ever visited, into `sectionToRegion`, into every region, into every
`RegionizedState` payload. And because **a region can only split when ground leaves it**, splitting
was impossible. Three attempts at the split scenario failed against this before anyone counted
removals. Same shape as §2: the method was always correct, it was simply never reached.

**The fix.** `Tessera.releaseChunk`, called from `ChunkMap.processUnloads` where the holder is
dropped from `updatingChunkMap` — server thread, inside the chunk tick, which is where a structural
change is allowed. The load half already had a backstop for the same reason (`ChunkEvent` is
mod-visible); the unload half never did.

**Proven:**

```
before: 105 sections,   0 removed, 2746 live chunks |    0 releases announced
after : 51 sections,  124 removed, 1210 live chunks | 5236 releases announced
        9 regions, 11 merges, 17 splits
```

**Two cautions, both paid for.**

1. `execute if loaded` answering *no* is **not** the same fact as a chunk having been dropped from
   the chunk map. I treated it as one for two commits and wrote a commit message saying the fix did
   not work when it did.
2. A section retires only when its **last** chunk goes, and a forceloaded chunk holds its neighbours
   for about three chunks. Releasing one section between two that stay loaded releases nothing. A
   bridge must be at least three sections wide for its middle to be clear of both borders — and a
   player holds their whole view distance on top of that.

---

## 4c. Tracker index: three defects, and what the shadow is worth

All three were found by the shadow within two hours of it first comparing anything, and two of them
were introduced by the fix for the first.

| | |
|---|---|
| `missing` on join | `addWatcher` skips ground the partition has not adopted; nothing revisited it. Fix: `reconcileWatcher` offers **every** wanted section, plus `RegionizedState.sectionAdopted` seeding from the tracking views. `da823ce05` |
| `surplus` from seeding | seeding wrote into the index without telling the feeder's record, so removal never saw it. `6c329ab43` |
| race on that record | the record was a plain `HashMap` and `addSection` is reachable from a region tick. Fixed structurally: `SectionWatchers` gained a reverse map, `reconcileWatcher` asks the index instead of being told, and `sectionsByPlayer` was **deleted**. `af92e19ba` |
| two predicates for one question | seeding used `view.contains` while the oracle used `sectionsOf`, which disagree for a non-`Positioned` view. `c77b9f2ec` |

**Verified in the field:** 76 534 comparisons agreed in one run, 14 718 in another, **zero
divergences**, across 252 sections added and 166 removed, 104 adoptions from tick, 7 016 chunk
releases, 9 splits and 12 merges.

**Still zero: `merged` and `splitMoves`.** Not for want of splits — nine happened. Split migration
only counts when a section moves to **another living region**, and every scenario tried produced
retirement instead: large releases retire ground rather than redistributing it, and surgical bridge
cuts released nothing because of the border arithmetic above. The recipe that has not been tried:

> Two force-loaded blocks, **both large enough to survive the cut**, joined by a bridge at least
> **three sections** wide so its middle is clear of both borders. The player in the **smaller** of
> the two blocks, further from the bridge than their view distance. Then release only the middle
> bridge section.

---

## 4e. `merged` and `splitMoves` are no longer zero — 2026-08-01

Both migration paths have now run against real data on ATM10, repeatably:

```
index: 18 merged, 18 split move(s), 2 retired, 0 orphaned, 8 seeded on adoption
       27 477 section comparison(s) agreed, 0 divergences
partition: regions 11, sections 94, largest 26, liveChunks 2510 - the starting shape, exactly
           96 added / 2 removed, 50 chunk release(s), 2 splits, 8 merges, 0 defects
           adoptedBy entitySectionIndex=1, declined 1964
ownership: 0 violations of 1 577 check(s), 0 unowned ticks, 0 placeless tickers
```

Two identical cycles of one `/forceload` toggle on build **21.1.290**, each producing **+9 merged,
+9 split moves, +1 retired** — nine because the player's tracking view covers exactly nine sections,
and that number was predicted before the server started and confirmed by counting comparisons per
tick. Every other delta matched too: regions 11 ↔ 10, sections 94 ↔ 95, largest 26 ↔ 44, live chunks
±25, releases +25. **The partition returns to its exact starting shape after each cycle**, which is
the property the two defects below were costing.

The comparison rate is worth keeping as a technique. A player's view covers a known number of
sections, the shadow compares exactly that many per tick, so `comparisons` over elapsed ticks
measures the *effective* view distance. It caught a client sitting at render distance 3 against a
server limit of 10 — one section watched instead of nine — before a toggle was spent on it. Trust the
rate, not the menu.

### The arrangement, and the arithmetic it rests on

Anchor of 5×5 sections, a three-section bridge, the player parked in the smaller block, exactly as
§4c prescribed — with one addition that turns out to be load-bearing: **each force-loaded section
holds exactly one chunk, at its local (4, 4)**, block `128·S + 64`. A forceload keeps a 5×5 block of
chunks at `FULL` (ticket level 31, `FULL` at 33, one level per chunk), so a centred chunk keeps its
whole halo inside its own section and nothing spills over a border. Force-loading a section *solid*
does spill, and the middle of a solid bridge keeps 32 of its 64 chunks. That is why the surgical cuts
in §4c "released nothing".

Everything is in `SplitMigrationCorridorTest`, including the three near-misses as tests that pass by
producing zero. The driver is `scratchpad/corridor.py` over RCON.

### The defect that had been hiding underneath, and the fix

The first cycle produced `merged +9` and `splitMoves 0`, and releasing the middle section freed
**nothing** — while `execute if loaded` answered *no* for every one of its chunks. Both facts at once:

```
execute if loaded  3978 / 3980 / 3982  ->  Test failed
partition          liveChunks 2536 unchanged, chunkReleases unchanged, sectionsRemoved unchanged
```

**Membership was admitted on one predicate and released on another.** Ground entered the partition at
the `FULL` transition (`ChunkEvent.Load`) and left when the `ChunkHolder` was dropped from
`updatingChunkMap`. A holder outlives `FULL` all the way to `ChunkLevel.MAX_LEVEL`, which on 1.21.1 is
**eleven levels further** — thirteen chunks past the nearest remaining ticket. A section is eight
chunks wide. **No section with a loaded neighbour could ever retire, under any arrangement.** Three
scenarios were designed against geometry that could not work, and the reason was never in the
geometry.

The eleven was obtained twice independently: back-calculated from a live-chunk delta (15 of 25 chunks
released), and read off `ChunkLevel.MAX_LEVEL - byStatus(FULL)`. `SplitMigrationCorridorTest` pins the
consequence rather than the number — holder reach **greater than** a section width — so a Minecraft
version that changes it fails a test instead of quietly restoring the old behaviour.

**Fixed** by moving both directions onto one predicate at `ChunkMap.onFullChunkStatusChange`, the only
notification vanilla issues for both crossings of the `FULL` boundary, on the server thread inside the
chunk tick. `Tessera.admitChunk` is the positive half and is counted, so `chunkAdmissions` and
`chunkReleases` can be read as a pair. `processUnloads` still calls `releaseChunk` as a backstop and
both are idempotent. Both call sites are now in `ProtectedCallSite` (19 total, WARN: a partition that
stops shrinking loses parallelism, not safety) and `ChunkMap` was added to the witness mixin.

The shape is exactly §2 and §4c again: **two individually correct halves that answered slightly
different questions.** That is now three times. When a piece of state is maintained from two places,
the question to ask is not "is each one right" but "are they the same predicate".

### `adopt` was following the ticker list onto ground the world had let go — fixed

The first fixed build still ended every cycle with the released section back in the partition and the
two regions merged again. `adopt` is the one membership path that does not go through full status, so
whatever it admits can never be released. The breakdown, added before touching anything, named the
caller on the first try and without a player online:

```
minecraft:overworld adopted [497, 500] from 'ticker:minecraft:chest'
Partition ... 1 adopted from tick (ticker:minecraft:chest=1)
```

A chest, on a chunk that had stopped being `FULL`. Its ticker is still in `blockEntityTickers`
because vanilla only drops tickers in `ChunkMap.processUnloads` — which for that chunk never runs,
its holder being held open by a neighbouring ticket. **Vanilla copes**: `Level.tickBlockEntities`
tests `shouldTickBlocksAt` before ticking anything, so the chest is skipped every tick.
**Bucketing did not test it**, and adopted ground for work that was never going to happen.

`RegionTickLoop.ownerForTicker` now asks the partition first (unchanged fast path), and on a miss
asks *vanilla's own predicate* — the same `shouldTickBlocksAt` the loop calls a few lines later, not
a second question of its own — before extending the partition. Ground that is genuinely being ticked
and unclaimed is still adopted, so the §4b backstop is intact. Declines are counted.

**Verified on the server, same command sequence on both builds:**

| | before | after |
|---|---|---|
| `adopted` | 1, `ticker:minecraft:chest=1` | **0**, `adoptedBy: none` |
| sections after the cycle | 79 | **78**, back to the starting value |
| regions | 10, merged again | **11**, still split |
| `declined` | — | 482 |

The general shape is worth keeping: **the partition must not follow a stale list onto ground the
world has released.** The ticker list is one such list. If another one turns up, the question to ask
is whether vanilla would act on the entry, and the way to ask it is to call vanilla's own predicate.

---

## 4d. Unattended soak harness

`scratchpad/soak.py` drives cycles over RCON: islands, entities, simultaneous TNT across regions,
merge/split churn, cross-dimension transfers, block entities, then a counter sweep and a log scrape
for thirteen defect patterns. Two runs, 200 cycles, 105 minutes:

**6.19 billion owned chunk reads against 25 030 foreign, 121 715 barriers over 694 652 region tasks,
~150 000 TNT, 0 violations in 1 616 902 checks, 0 findings.**

One thing it found was not the engine: MSPT climbed 7.8 ms → 92 ms over 140 cycles and dropped back
to 9.4 ms the instant 1 506 leftover entities were killed. The cleanup radius was smaller than an
explosion throws items. Worth knowing anyway: **1 500 entities cost this modpack about 85 ms a
tick.**

### With the corridor in the programme — 400 cycles, 53.5 min, 2026-08-01

The version that matters now closes and reopens the bridge every cycle, so the two migration paths
run repeatedly instead of once, and run while two regions are genuinely ticking entities.

```
merged 3636   splitMoves 3636   retired 404   orphaned 0
merges 410    splits 404        splitsDeferred 0   defects 0
regions 11    sections 94       largest 26    liveChunks 2510   <- the starting shape
742 959 comparisons, 0 divergences
Barriers 15 549 over 31 098 tasks | owned reads 156 330 499 | foreign 0 | pumped 17
0 violations of 129 838 checks | 0 unowned ticks | 0 placeless tickers
```

Three of those are only worth anything together:

- **3636 is 404 × 9, exactly.** Every one of 404 splits moved the nine watched sections, not eight
  and not ten.
- **`retired` is 404, not 3636.** One section retired per cycle — the released one, and only it. An
  unsurgical cut would show a multiple here.
- **15 549 barriers with 0 foreign reads.** This did not run on an idle server. 156 million chunk
  reads from owning regions, none foreign, while the partition came apart and back together 404
  times.

Each cycle asserts the partition back to its exact starting section, region and chunk counts, which
is the statement that a merge and a split undid each other and left nothing behind. Waiting is on
the counter that must move rather than on a quiet period, so a read taken too early costs seconds
instead of being reported as a failure — the old settle loop could not tell those apart.

**The scrape needed fixing before its output was worth reading.** It reported 114 exceptions and a
watchdog warning on a completely clean run: 112 × `Cannot get config value before config is loaded`
from mod loading, two mod registry warnings, and one `Can't keep up` during the initial chunk load,
all minutes before the first cycle. It now records the log size at start and reads only what the run
itself appended. A detector that fires on every boot is one people stop reading — the same argument
§6 makes for marking optimizer entries MEASURED rather than claiming a measurement.

**The soak needs a real player parked on the platform.** Watchers come from tracking views and
nothing else produces them, so without one `merged` and `splitMoves` cannot move. The harness checks
for that first and refuses to start rather than counting zeroes for an hour.

---

## 4f. The tick profiler, and what it said first — 2026-08-02

Eleven optimisations were proposed for this engine over two rounds. Five had a premise that does not
hold for 1.21.1 or for this codebase: collision iteration already uses a cursor and does not box,
chunk saving already goes through `IOWorker`, the entity index is already a primitive spatial hash
that we had already regionised ourselves, and the inbox described as empty had delivered 276 250
messages. **Nobody knew where a region tick's time went**, so every argument about the rest was
unfalsifiable.

`RegionTickProfiler` times the phase boundaries the tick already had — entity buckets, block-entity
buckets, grouped chunk work, the inbox drain, the barrier, and the whole entity pass as the server
thread sees it. Thread-local `long[]`, merged on read, two `nanoTime` calls per phase per region per
tick. `/tessera profile`, `/tessera profile reset`.

**Wall time and CPU time are reported apart and never summed.** Entity phases run on several threads,
so their total legitimately exceeds the clock; the barrier is wall time on the server thread. Their
ratio is the number worth having.

### What it said, on ATM10 with a real player

| | standing still | flying into new ground | two regions, load verified |
|---|---|---|---|
| regions per barrier | 3.0 | — never dispatched | 2.0 |
| `barrier` mean | 22.9 ms | — | 9.0 ms |
| `entities` mean | 7.5 ms | 8.2 ms | 6.4 ms |
| `parallelism` | 0.98 | 0.00 | **1.43** |

**Flying dispatched nothing at all** for three minutes: `runParallel` needs `countNonEmpty() > 1`, and
exploring gives one region with entities. **The scheduler is not broken** — the last column shows two
regions genuinely overlapping. 12.9 ms of entity CPU per tick completed in 9.0 ms of wall time; serial
would be 12.9, balanced-parallel would be 6.4. `parallelism = 1 + min/max`, so 1.43 means the two
regions were about 1 : 2.3 in size and the barrier waited on the larger.

**The ceiling is region count and balance, not worker count.** Twenty-three workers cannot help a tick
that has one region holding entities. Not one of the eleven proposals moves either number.

### Two ways this measurement was wrong before it was right

The first two-region reading came back at 0.97 and looked like proof that dispatch was serial. It was
not: the load never existed. Sixty pigs summoned at y=200 fell and died, and `Entities: 26` at the end
said so. The third attempt killed its own load with a `run kill` where a `run execute if` was meant.
The fourth summoned onto a platform whose chunk had been un-force-loaded hours earlier.
**Verify the load before the measurement and again after it**; `soak.py` and the corridor harness do
this, and the profiler runs should too. A phase total from a load that was not there looks exactly
like a phase total from a load that was.

Beware also that the alarming counters in the flying segment — 229 863 pumped chunk tasks, 25 786
foreign reads, 18 ownership violations — belong to *chunk generation under movement*, not to the
steady state. The verified two-region run showed 64 pumped, 0 foreign, 0 violations.

---

## 4g. The addEntity violations, attributed — 2026-08-02

```
Violations: 9 of 3 601 250
Spawns: 9/9 routed  Local: 1233  Unowned ground: 0  No claim: 0  Exempt: 0  Delivered: 9
```

**Nine violations, nine deliveries, and every other exit at zero.** The cause is the *delivery*
path: a routed spawn arrives in its destination region, `postIfForeign` recognises the delivery by
its `DELIVERING` flag and returns `false`, and the assertion behind it fails. `SpawnRouter`'s own
documentation predicted it — *"if the ground has changed hands since, the ownership assertion
downstream reports it rather than this class hiding it"* — but nothing had ever connected that
sentence to a measurement.

Between posting on tick N and delivering on tick N+1 the partition can split. The message then runs
under the **old** region's claim while the section belongs to a new one, which is a genuine
cross-region write. Rare — nine in 3.6 million checks — and real.

**§4a was wrong on both counts.** It blamed `unattributed` and rapid teleporting; both were zero
while this fired. It took making the exits exhaustive to find out, which is the whole lesson: four of
the five ways out of `postIfForeign` were counted, the fifth was not, and four zeroes explained
nothing while looking like they explained something.

### The repair, and the repair that was written and then deleted

The obvious fix was a bounded retry: on delivery, re-check ownership and hand the spawn on to
whoever owns the ground now, at most twice so two regions cannot trade a mob forever. It was
written. **Then it turned out it can never fire.** There are three ways a section can leave the
region holding the message, and only one of them is reachable:

| | |
|---|---|
| **Split** | `ThreadedRegionizer.removeSection` refuses to split a region whose inbox is not empty — and the message is in it. Deferred, not performed. |
| **Merge** | `Region.absorb` calls `inbox().transferTo`, so the message travels with the ground and the survivor covers it. |
| **Retire** | The chunks unload and the section leaves the partition. **Reachable**, and a moving player does it continuously. |

After a retire there is nobody to hand anything to — `regionAt` answers null, and posting to a region
that does not exist is the silent deletion this design rejects. Nor is the insert unsafe: no region
owns that ground, so nothing can be racing for it. **It is the `unattributed` case arriving through
the delivery door**, and what it needed was to be counted as that.

So the retry was deleted before it shipped. A mechanism whose counter can only ever read zero is the
thing §2 and §4a keep punishing, and this one would have been built with the reasoning already on
screen. `SpawnRouter.groundRetiredUnderDelivery()` counts it instead, it is on the monitor as
`Retired under`, and it should track the violations at that call site one for one — a divergence
means something else reaches the assertion and the attribution has stopped being the whole story.

**Two things the tests had to learn.** The first version of them had the delivery callback write
straight into a list, so it never re-entered the router and never reached the delivery branch at all;
production re-enters through `addFreshEntity`, and the test helper now models that recursion. And the
section guard — which keeps a spawn happening *elsewhere* during a delivery from being attributed to
that delivery — survived its first red check untouched, because nothing asserted on it. Both are
pinned now.

---

## 4h. The clean room is where the multi-player question belongs

Every measurement in this phase had **one player**. That is the largest untested axis left: the
tracker shadow compares `index[S]` against the set of players whose view covers S, and with one
watcher that comparison is a singleton on both sides. Two overlapping views are the first time it is
a set comparison at all.

It cannot be tested on the ATM10 sandbox from one machine. That client costs 9.3 GB resident; two of
them plus a 10 GB server on 32 GB is close enough to swapping that the measurement would describe the
page file. **The clean room costs about a tenth of that** and is the right place anyway — the
question is about the engine, not about 451 mods.

It is already configured for it, and had been for a while:

```
online-mode=false     any username, so no second account is needed
rcon.port=25576       different from the ATM10 sandbox, so both can run at once
mods/                 the companion only
trackerShadow=true
```

Two things to know before running it:

- **The game port collides.** Both servers want 25565; the second to start dies with
  `BindException` and then throws a confusing `NullPointerException` in `saveAllChunks` on the way
  out, because no level ever loaded. Stop one, or move the other's `server-port`.
- **`ownership=STRICT` was set here**, which throws on the first violation. Given that a run produces
  between one and nineteen of them, that is a stop after two minutes rather than a measurement. It is
  `LOG` now; put it back to `STRICT` once a clean run exists to protect.

The harness takes `TESSERA_SERVER` to choose which server it reads `server.properties` from. Reading
the port and password from the wrong one is a whole evening of measuring a server nobody is on.

---

## 4i. Two players, at last — 2026-08-02

Clean room, two accounts, 5 657 blocks apart so the partition has no choice but to make two regions.
Five minutes, mob spawning on, 209 entities.

**The question this was for is answered.** The tracker shadow compared **165 810 sections with two
overlapping views and diverged on none of them**, with 49 sections seeded on adoption and 699 skipped
outside the partition. Until now every comparison in this project was a singleton against a
singleton; this is the first time `index[S]` was a set on both sides.

```
regions 3   sections 36   liveChunks 1299   defects 0
0 violations of 3 693 checks | 0 unowned ticks | 0 foreign reads | 0 spawns routed
index: 165 810 comparisons, 0 divergences, 208 transitions, 49 seeded
```

### And a performance finding that is new and uncomfortable

```
entities   15406   14 619 ms CPU   mean  948 us   p50 <=1024   max 22 792
chunkWork  18003   25 562 ms CPU   mean 1419 us   p50 <=2048   max 22 276
barrier     6001   24 093 ms wall  mean 4014 us   p50 <=2048   max 24 888
parallelism: 0.61
```

**Below one.** The barrier waits 4 ms per tick while the three regions together do 2.4 ms of entity
work. With about a millisecond of entity work per region, dispatching it costs more than doing it.

Do not conclude "the barrier is pure overhead" from that number yet, because it is measured around
`RegionTickScheduler.runAndAwait`, and that call does two things: it waits, and it **runs chunk tasks
on behalf of blocked workers** — 3 831 of them in this run. Chunk tasks can be generation. So the
denominator contains real work that the numerator does not, and the ratio is a lower bound on
efficiency rather than a measure of waste.

**The next instrument is therefore to time the pumping separately inside the barrier.** Until that
exists, "the barrier costs more than it dispatches" and "the server thread did the workers' chunk
loading" are the same number, and they need opposite responses.

Note also that `chunkWork` — scheduled ticks and block events — is now the largest phase at 25.6 s
against the entity phase's 14.6 s. Every optimisation proposed for this engine so far aimed at
entities.

---

## 4k. The barrier, split — and 0.61 finally means something — 2026-08-06

**Build 21.1.306.** `BARRIER` was one number containing two things, and §4i could not act on it. It is
now four whose parts sum to the whole:

| | |
|---|---|
| `barrierPump` | a chunk task ran for a blocked worker — **work** |
| `barrierProbe` | asked the chunk queue, nothing there — the cost of asking |
| `barrierIdle` | parked with nothing to do — **waiting** |
| residual | `BARRIER` minus those three: submit, future scan, drain |

`dispatchParallelism` divides entity CPU by the barrier **minus the pumping**, so it is a statement
about dispatch alone. `pumpShare` says which of §4i's two readings applies. The residual is printed
rather than folded into the waiting, because a remainder nobody names is where the next ambiguous
number comes from.

`BARRIER_PUMP` is recorded on the same branch as `PUMPED_TASKS`, so the counter is the witness that
the phase timed tasks that ran, and the panel prints the two against each other.

### The answer

```
one player moving through ungenerated ground, 300 s, clean room
barrier      6000   48 981.1 ms wall   mean 8163 us   p50 <=8192
  pump      400.9 ms (0.8 %) over 220 718 tasks — 1.8 us each
  probe      37.8 ms      idle 48 466.2 ms (98.9 %)      residual 76.2 ms (0.16 %)
parallelism 1.46 -> dispatchParallelism 1.47
```

**220 718 pumped tasks — 58 times §4i's 3 831 — cost 0.8 % of the barrier.** So §4i's 0.61 was
*waiting*, not the server thread doing the workers' chunk loading. The two readings that needed
opposite responses are one reading. **The task count was never a measure of the cost**, and every
sentence in §4f and §4i that leaned on 3 831 as evidence of load was leaning on nothing.

### The crossover, which is the number the architecture turns on

Two players parked 5 657 blocks apart, entity load raised in five steps, 150 s and 3 000 barriers
each, `pumpShare` 0.0 % throughout so every reading is dispatch against waiting and nothing else:

| mobs/site | entity CPU per region | barrier mean | `parallelism` |
|---|---|---|---|
| 4 | 2 041 us | 6 699 us | 0.61 |
| 16 | 2 370 us | 10 279 us | 0.46 |
| 48 | 3 065 us | 8 576 us | 0.71 |
| 120 | 4 792 us | 10 612 us | 0.90 |
| *(moving, real)* | *5 137 us* | *8 163 us* | *1.50* |
| 240 | 8 296 us | 11 702 us | 1.42 |

**Dispatch starts paying for itself at roughly 5 ms of entity CPU per region per tick.** Below that
this engine is slower than serial ticking, and that is the architecture at its lower end rather than
a defect. Median and mean agree closely (barrier mean 8 163 against p50 <=8 192), so this is not an
outlier artefact.

**The fixed bookkeeping is 12 us per barrier** — 32 to 40 ms across 3 000 barriers at every level,
flat with load. Anyone arguing that the dispatcher's own overhead is what makes small servers slow is
arguing about 0.02 % of wall time.

### What the threshold is still missing, and why nobody should hard-code it yet

Barrier wall exceeds the mean region's entity phase by **3.4 to 7.9 ms**, and that gap is in neither
the residual nor the pump. Its source is visible in `runParallel`: the `ENTITIES` clock starts
*inside* the submitted task, so everything between `pool.submit()` and a worker picking the task up
is inside `BARRIER` and inside no phase at all.

```java
tasks.add(() -> {
    long phase = RegionTickProfiler.begin();   // starts when the worker BEGINS, not at submit
```

That is the same disease this section cured, one level down: one number containing two things. **Time
the queue latency before setting any threshold** — if it is worker wake-up and it is fixable, the
crossover moves down and an adaptive dispatcher gets smaller or stops being worth building. Setting a
switch to an unexplained number is what §4f spent eleven proposals learning not to do.

### The pump witness was on a different clock from what it witnessed

Within an hour of the pairing being built it fired in the field:

```
pump timing disagrees with the pump counter: 160 585 samples against 220 718 tasks
```

Nothing was wrong. `/tessera profile reset` clears `BARRIER_PUMP`'s sample count and leaves the
scheduler's `LongAdder` alone, because the monitor reads that one cumulatively since boot — so the
check compared a since-reset number against a since-boot one.

**Two places, each individually correct, answering slightly different questions.** §8 lists four
instances of that shape; this is the fifth, produced by the mechanism written to catch it. A false
alarm costs a detector its credibility the first time it fires, which is the whole argument for
having one. `pumpedTasksSinceProfileReset()` is rebased by `RegionTickProfiler.reset()` and the panel
compares against that; the cumulative counter is untouched.

### The shadow, with two players, for a whole session

```
regions 4   sections 40   liveChunks 1378   defects 0
splits 4   splitsDeferred 0   sectionsAdded 272   sectionsRemoved 232
index: 966 508 comparisons, 0 divergences, 701 transitions, 227 retired, 0 orphaned
```

**966 508 comparisons against §4i's 533 586**, across chunk generation, four real region splits and
227 retirements. On shutdown: all partitions satisfied, no ownership violations.

### Two harness defects from the same run, both of the house type

- `movement_probe` asked whether **anybody** had moved rather than whether **everybody** had, and
  passed a run billed as two players moving in which one travelled 3 283 blocks and the other 3. The
  measurement above is therefore *one* moving player, and is labelled that way. `min`, not `max`.
- `crossover` recorded means with no medians, which §4f names explicitly. Both fixed; the medians
  above come from the corrected script.

---

## 4l. The barrier was asleep — 2026-08-06, later the same day

**Build 21.1.311.** §4k left 3–8 ms of every barrier unattributed and named two candidates: worker
wake-up, or work the region task does outside its entity phase. `QUEUE_WAIT` and `REGION_TASK` were
built to tell them apart. **Both were wrong**, and the instrument said so:

```
queue wait 144.9 ms   hidden work 2.4 ms   barrier 35 393.1 ms
park: 14 730 us mean for a 50 us request — 294x, one park per barrier
verdict: NEITHER — the two together explain 1 % of the parked time
```

Workers start in 30 us. `regionTask` and `entities` are the same number, so nothing hides in the
task. **`LockSupport.parkNanos(50_000)` returns after the host's scheduling quantum, not after
50 us.** Measured at 1 704, 11 359 and 14 730 us across three runs of identical load — the signature
of a timer resolution that is global Windows state other processes raise and drop. The barrier
submitted, polled once, slept, and woke fourteen milliseconds after the work had finished. Thirty per
cent of a tick budget, on an empty world.

**Every `parallelism` figure this project ever published was measured through that.** 0.98, 1.43,
1.11, 1.57, 0.61 and the whole §4k crossover curve. The two-player runs read better than the empty
ones partly because a running Minecraft client raises the host timer resolution.

### The verdict had to be able to lose

Its first version compared the two candidates only against each other and always crowned one — it
reported "thread scheduling" on the run above, where queue wait was 155 ms against a 34 149 ms
barrier. A detector obliged to produce a winner produces one from a field of losers, and that reads
exactly like an answer. It now measures both against the parked time they are supposed to explain.

### Spin, then park

Short `onSpinWait` bursts that **return to the top of the barrier loop** — not a wait of their own,
because the server thread must keep servicing the chunk queue or the Create: Aeronautics deadlock
comes back in new clothes. Bounded at one millisecond, then it parks as before, so a 40 ms region
does not burn a core. `-Dneoforge.tessera.barrierSpinNanos=0` restores the old behaviour exactly,
which is what makes A/B possible on one build.

**A/B on one server, one world, one load, with the load asserted equal before the comparison counts:**

| | A (no spin) | B (spin) |
|---|---|---|
| region task count | 4 800 | 4 800 |
| entity CPU | 3 132.8 ms | 2 955.8 ms |
| **barrier total** | **35 352.7 ms** | **2 772.6 ms** |
| barrier p50 | 16 384 us | 1 024 us |
| parks | 2 402 | 81 |
| `parallelism` | 0.09 | 1.07 |
| resolved by spinning | 0 | 2 353 of 2 524 |

**A 92.2 % reduction in barrier wall time for 1.2 % of one core** (1 441.6 ms of spin in a 120 s
window). Across the whole crossover run afterwards: 16 436 of 22 914 barriers never parked, and the
parks that remain fell from 14 730 to 960 us.

### The crossover, re-measured, and it is gone

| mobs/site | entity CPU/region | barrier mean | `parallelism` |
|---|---|---|---|
| 2 | 296 us | 885 us | **1.00** |
| 8 | 324 us | 650 us | 1.49 |
| 24 | 302 us | 422 us | 2.14 |
| 60 | 609 us | 772 us | **2.36** |
| 150 | 1 279 us | 2 194 us | 1.75 |
| 300 | 2 600 us | 4 256 us | 1.83 |

**The lowest rung this harness can produce reads exactly 1.00.** The §4k crossing at ~5 ms was
mostly that park; it has fallen by at least a factor of seventeen and out of the measurable range.
Peak 2.36 against a ceiling of 3.0 with three regions.

**This retires the adaptive dispatcher** before anyone built it. A serial fast path would now save
nothing, because there is no load where dispatching loses. The proposal was sound; what it was meant
to compensate for was a sleep.

### Three things this curve does not say

- **It does not isolate work per region.** Entity CPU is flat from 296 to 302 us across levels 2 to
  24 while `parallelism` goes 1.00 → 2.14. What grows there is the number of regions *holding*
  entities, which is what §4f named as the real ceiling. The §4k curve had the same flaw unnoticed.
- **It is not monotonic** — 2.36 falls to 1.75 and returns to 1.83. There is no explanation here
  because there is not one yet. Region imbalance is the obvious suspect and suspicion is not a
  finding.
- **It is not comparable row-for-row with §4k's**, which had players in the regions whose natural
  spawning dominated the entity work. Only the question "where does it cross 1.0" carries across.

### The budget was calibrated on the wrong world, and ATM10 said so

**The 92 % above is a clean-room number and it did not transfer.** Taken to ATM10 with 451 mods, the
one-millisecond budget caught **1 barrier of 4 201**. Region tasks there take 2 166 us against the
clean room's 641, so the budget expired before the work finished and the barrier parked anyway —
paying a millisecond of core on each of 4 200 barriers to arrive at exactly the 8.8 ms sleep it
existed to avoid. `parallelism` 0.52.

A budget shorter than the work is worse than no budget at all. Pinning it to 6 ms by hand took ATM10
to 3 702 of 3 783 and `parallelism` to 1.85, and would have been wrong again for a heavier world.

**So the budget now comes from the load**: half again the slowest region task recently seen — the
slowest, not the mean, because a barrier ends when its last region does. Weighted at one eighth, and
clamped to [250 us, 10 ms]. The same code, unchanged, in two worlds:

| | clean room | ATM10, 451 mods |
|---|---|---|
| slowest-region estimate | 0.56 ms | 2.04 ms |
| **budget it chose** | **0.84 ms** | **3.06 ms** |
| resolved by spinning | 3 154 / 3 162 (100 %) | 3 924 / 3 955 (99 %) |
| `parallelism` | 1.70 | 1.83 |
| spin cost | 1.0 % of a core | 3.6 % of a core |

It also beat the 6 ms constant hand-picked for ATM10 on every axis — 99 % against 98 %, 7 605 ms of
barrier against 8 416, 9 % less core burned — **at half the budget**.

**This is the fourteenth proposal in this document to be right about a symptom and wrong about a
number.** The pattern now includes one of my own: a constant derived from a single measured world,
shipped as though it described the engine.

### And it is largely a Windows result

`parkNanos` granularity on Linux is typically two orders of magnitude better. The engine was never
this badly hurt there, and the gain will be a fraction of 92 %. **Nobody has measured Tessera on
Linux.** Until somebody does, the headline number belongs to one host.

---

## 4m. Fifty minutes on 451 mods, moving the whole time — 2026-08-06

**Build 21.1.313.** One player, AFK, carried in spectator mode along a straight heading through
ground that had never been generated. **56 640 blocks in fifty minutes**, 1 180 steps, mob spawning
on, with a second populated region held on force-loaded ground so the barrier had something to
dispatch — without it `countNonEmpty() > 1` fails and the run would have said nothing (§4f).

```
Barriers 65 893 over 202 777 tasks    Owned reads 536 177 980   Misses 3   Foreign 82 770
Violations 1 of 36 620 678 checks
sectionsAdded 1 449  sectionsRemoved 1 378  merges 5  splits 32  splitsDeferred 0  defects 0
index: comparisons 457 997  transitions 1 257  retired 1 374  orphaned 0

barrier = 71 222 ms pump + 10 650 probing + 178 071 spinning + 9 074 parked + 20 770 submit
resolved by spinning 63 894 of 65 893 (97 %)   budget 9.08 ms from an estimate of 6.05 ms

parallelism 1.84     dispatchParallelism 2.44     pumpShare 24.6 %
```

### The two ratios finally differ, and it changes the answer

**`parallelism` 1.84 against `dispatchParallelism` 2.44** — a third apart, and the gap is exactly the
**24.6 %** of barrier wall time that is chunk work for blocked workers. This is the first run in
which the split built this morning matters materially rather than academically: every earlier
measurement had a pump share under 2.5 %, so the two agreed and the distinction looked pedantic.

Under continuous chunk generation it is not pedantic. Reading 1.84 as the dispatch's throughput
understates it by a third, and the work in the difference is work the server thread had to do
whatever the dispatcher did. **§4i's worry was right about the mechanism and wrong about the run**:
the pump does become large — just not in the steady state where 0.61 was measured.

### The adaptive budget converged on its own

`spun%` climbed 89 → 96 → 97 % over the first ten minutes and held there. The budget oscillated
between 3.86 and 10.00 ms, settling near 5–6 ms and touching the ceiling twice. Nobody set it.

### One violation, and it points the other way from §4g

```
Spawns: Local 20 316  Unowned ground 1  No claim 0  Exempt 0  Delivered 4  Retired under 0
```

`Unowned ground: 1`, `Retired under: 0`. **§4g attributed these to the delivery path and declared
§4a's "rapid teleporting" hypothesis wrong — both of its counters were zero at the time.** This run
*is* continuous teleporting, and here the delivery path is clean while the unowned-ground exit fires.

And the shutdown log carries the stack trace, which names a third mechanism entirely:

```
thread 'Server thread' touched block 193635, 31, 184733
  while holding Region[overworld#27, 8 sections]

  ServerLevel.addEntity:970          <- the assertion
  ServerLevel.addFreshEntity
  Block.dropResources                <- an item drop
  Level.destroyBlock
  GrowingPlantBlock.tick             <- a growing plant destroying itself
  ServerLevel.tickBlock              <- a scheduled block tick
```

**Not natural spawning at all.** A growing plant — kelp, vine, bamboo, cane — whose scheduled tick
destroys it; the drop goes through `addFreshEntity` into the spawn assertion; and the block sits
outside the claim the server thread was holding at the time.

| | mechanism |
|---|---|
| §4a | rapid teleporting, spawn landing on unowned ground |
| §4g | the delivery path after a retire |
| **§4m** | **a scheduled block tick whose drop falls outside the held claim** |

So there are at least **three distinct routes to one assertion**, reached by different scenarios —
which is exactly why §4j item 3 says not to build a fix until an occurrence attributes itself. The
retry that was written and deleted aimed at the delivery door and would never have touched this one.

**A hypothesis, recorded as one:** the ground may have changed hands between the scheduled tick being
bucketed and the tick running — this run moved 1 449 sections in and 1 378 out. That is the same
shape as §4g's cause and it is a suspicion, not a finding. The next step is a counter at the
bucketing site, not a repair.

### What the run did not do

One player, not two. §4j item 2 asks for real players and hours; fifty minutes with one is more than
the previous best and is not what the item asks for. The tracker shadow ran throughout and diverged
on nothing, but with a single watcher its comparison is a singleton against a singleton and proves
less than the clean room's 966 508.

**A piston flying machine was the intended vehicle**, which would have closed the "piston machine
across a region border" entry at the same time. Four candidate layouts were built, raced for fifty
seconds, and **none of them flew**; the harness refused to hand any of them over rather than let a
stationary machine produce a plausible profile. That entry stays open.

### Two harness defects, both in the reporting rather than the measuring

- The voyage announced **37 findings for one event**: its check tested `if value:` rather than
  `value > previous`, so a violation that appeared at minute 13 and never moved was re-reported at
  every snapshot for the rest of the run. A count is a level, an alarm is an event, and
  "findings: 37" is the sort of number somebody acts on.
- The first poller died on a `SyntaxError` in its own regex *after* the voyage had started — the
  worst moment for a watcher to be the thing that breaks. The run was unharmed and unobserved for
  four minutes.

---

## 4n. `PoiManager` is a fifth bounded exception, and nobody knew — 2026-08-06

**Found by a third party, on a 6-vCPU VPS, with three players, within an evening of being handed the
package.** Not by any measurement in this repository.

```
java.lang.ArrayIndexOutOfBoundsException: Index -1 out of bounds for length 129
  at LongLinkedOpenHashSet.removeFirstLong
  at LeveledPriorityQueue.removeFirstLong
  at DynamicGraphMinFixedPoint.runUpdates
  at PoiManager$DistanceTracker.runAllUpdates
  at PoiManager.sectionsToVillage
  at ServerLevel.isCloseToVillage
  at MoveThroughVillageGoal.canUse
  at Mob.serverAiStep
  ...
  at RegionTickLoop$Buckets.lambda$runParallel$0     <- on a region worker
```

**A data race on level-wide state, reached from a region worker.** `PoiManager.DistanceTracker` is a
`DynamicGraphMinFixedPoint` over a `LeveledPriorityQueue` backed by a `LongLinkedOpenHashSet` — one
structure per level, no synchronisation, and vanilla only ever touches it from the server thread. Two
mobs in two different regions asking "am I near a village?" mutate it concurrently. The negative index
is the corrupted set.

`ARCHITECTURE_HANDOVER` §3 lists three bounded exceptions and names `TrackedEntity.seenBy` as a weaker
fourth. **This is a fifth and it is in none of them.** Grep confirms `PoiManager` appears nowhere in
`tessera/` or in `patches/`: it was never identified, never guarded, never counted.

### Why every measurement in this document missed it

Three conditions have to coincide: two regions holding mobs with `MoveThroughVillageGoal`, a village
in range, and the timing. **Every synthetic load in this repository used cows**, which do not have
that goal. The fifty-minute ATM10 run (§4m) had one player and one moving region. The clean room has
no villages worth the name.

It is not a rare race once the conditions exist — it is a certainty over hours, which is exactly what
§4j item 2 says about the defects this project pays for.

### Why the ownership check did not fire

`Tessera.ensureOwned` guards block writes. The POI distance graph is not a block write; it is
level-wide bookkeeping that mob AI mutates in passing. The model did not miss it — nobody ever put a
check there. **`0 violations of 36 620 678 checks` was true and said nothing about this**, which is
the sharpest illustration this project has produced of its own rule: a counter answers the question
it was pointed at and no other.

### Immediate position

**`-Dneoforge.tessera.parallel=false` is the only responsible setting for a server people are on**
until this is guarded. That turns Tessera off; the alternative is silent world corruption.

### What the fix is not

It is not the barrier spin. The watchdog crash reported one minute later (a 60 s tick) is downstream
of this corruption, and the first attribution in this session's log — pointing at the spin because it
was the newest change — was wrong. The second crash file settled it.

### What the fix needs, in order

1. ~~**A check at the call site**~~ **Done, §4o.** Five call sites, a counter pair of its own, and
   the found site turned out to be one door of five.
2. **Then a decision about the state's nature** (§9 rule 1). The POI graph is level-wide and
   position-keyed at the same time — it may be partitionable like the tracker index (§4), or it may
   have to be posted to the level region like the inbox. That is a design question, not a patch.
   **Do not start it before a run says how often each door is actually used** — §4o's counters exist
   to answer exactly that, and choosing a mechanism before reading them is the fifteenth optimisation
   with a right symptom and an unknown number.
3. ~~**A search for the others.**~~ **First pass done, §4p. There is a list now, and it has four
   entries besides `PoiManager`.**

---

## 4o. The POI check, and the four doors nobody was looking at — 2026-08-06, late

**Detection, not repair. The race is still there; it is now counted and reported instead of silent.**

### `ensureOwned(Level)` could never have caught this, and that is the interesting part

The handover suggested `ensureOwned(Level)` as probably the right form, and told the next session to
check what it actually guarantees before using it. It guarantees less than its name suggests:

```java
public boolean coversLevel(ResourceKey<Level> otherDimension) {
    return this.dimension == null || this.dimension == otherDimension;   // Region.java:180
}
```

It answers *"is this claim about this level at all"*, and its own javadoc says it is deliberately
weak because a call site with no position cannot be answered precisely. The worker in the crash held
`overworld#27`, eight sections — **it would have passed**. The question needed here is not "is this
part of my level" but "am I the only thread running", and only the level-wide claim answers that.

That predicate already existed: `requireLevelWideClaim`, guarding level-wide *phases* (the player
list, entity section bookkeeping). It is now also asked of level-wide *structures*, and it is
deliberately the same predicate rather than a second one that agrees today.

**It did not count its checks.** Six call sites, no denominator, since it was written — the exact
shape of §3 in TESSERA.md, in the mechanism built to enforce §3.

### The found site is one door of five

| door | reached by | severity |
|---|---|---|
| `PoiManager.sectionsToVillage` | `MoveThroughVillageGoal.canUse` — **the crash** | FATAL |
| `PoiManager.setDirty` | **every POI block placed or broken** — beds, workstations, portals — via `onBlockStateChange`, on the worker owning the block | FATAL |
| `PoiManager.onSectionLoad` | chunk loading | FATAL |
| `SectionStorage.getOrLoad` | **every villager brain**: `findClosest` on beds and workstations, and it *writes* — `readColumn` puts into the map on first touch | FATAL |
| `PoiManager.tick` | the legitimate level-wide path, which must always pass | WARN |

**The second structure is not the tracker.** `SectionStorage` holds one
`Long2ObjectOpenHashMap<Optional<R>>` and one `LongLinkedOpenHashSet` for the whole level, and
`getOrLoad` mutates the map. `PoiManager` is its only subclass. So a read from one worker can be
concurrent with a rehash from another, on a path with no village anywhere near it — the crash needed
a village, this does not.

`PoiManager.tick` is checked **because it must pass**. A detector that only sits on paths already
suspected of being wrong cannot tell "never violated" from "never reached", which is how this defect
survived to be found on somebody else's hardware.

### A second counter pair, not a bigger first one

`levelWideChecks` / `levelWideViolations`, printed on their own line by `/tessera monitor` and in the
shutdown summary, **and reported even when both are zero**.

Folding them into `violations`/`checks` was the obvious thing and it is wrong. Those answer "did a
thread write ground it does not own", at block granularity; a busy villager server would bury a
single block violation under a million POI reports, and the published figure — one violation in
36 620 678 checks — would quietly start meaning something else than it meant when it was published.
Two questions, two numbers. The *reporting* path stays shared: one place that logs, dedupes by call
site and honours `STRICT`.

### What is now true, and what is not

- The five call sites are in the patched sources, in `patches/`, and in `ProtectedCallSite.ALL`
  (**19 protected call sites becomes 24**). `LevelWideStateCheckTest` reads them back out of the
  sources and **requires the check to be the first statement** — a check after the mutation reports
  corruption that has already happened. Verified red by deleting one: `everyEntryIntoTheLevelWideStructuresIsChecked` fails.
- **No server run yet, so every one of these counters is still zero.** Nothing here is a measurement.
  The first run is the point: it says which doors are hot, and that is the input to step 2.
- The check does not stop the race. Under `LOG` it reports and proceeds — the corruption still
  happens. `-Dneoforge.tessera.parallel=false` remains the only responsible setting; `STRICT` now
  turns a silent corruption into a crash at the tick that caused it, which is a debugging tool, not
  a fix.

### A guard caught me, which is the first time one has

The companion's `CallSiteVerifierTest` refused the build: `PoiManager` carried a protected call site
that `MixinCallSiteWitness` did not target, so the verifier would have reported it as "not verified"
forever — reading exactly like a pass. That test was written for this and this is the first time it
fired against real work.

Its target list was **a hand-kept copy** of the mixin's, which is §8's shape again: two places
maintaining one fact, agreeing right up until something is added to one of them. It now reads the
mixin's source.

---

## 4p. The state question, and the list that did not exist — 2026-08-06, later still

### The merge radius answers the state question, and a counter has to confirm it

The POI structures are level-wide **containers** holding **position-keyed contents**. That is not one
nature but two, and which one dominates decides the repair:

- if every violating access names ground the calling worker already owns, only the container is
  shared — it partitions like the tracker index (§4), and **nothing has to be posted**;
- if some name ground it does not own, partitioning alone loses those accesses and they need the
  inbox, one tick late.

**The architecture predicts the first.** POI distance propagates `MAX_VILLAGE_DISTANCE = 6` vanilla
sections — 96 blocks — and a partition section is 128 blocks with a merge radius of one, so any two
sections within 128 blocks of each other are guaranteed to share an owner (TESSERA.md §2). A mob's
POI query cannot reach past its own region. **That is an argument, not a measurement**, and this
project has an eleven-entry list of arguments that were right about the symptom.

So `levelWideAccessesInClaim` / `levelWideAccessesOutsideClaim` classify every violating access
against the claim it was made under, printed on the shutdown line under the violation count. One run
with villagers in two regions settles the design.

**Do not build either mechanism before reading that pair.** A partitioned POI store is a week of work
and it is the wrong week if the number comes back non-zero.

> One trap, pinned by a test: a vanilla `SectionPos` is sixteen blocks on a side and a partition
> section is 128. Reading one packing as the other yields a number that is plausible, wrong
> everywhere except at the origin, and would have said "everything is in claim" on any test that
> started at 0, 0. `aViolatingAccessIsClassifiedAgainstTheClaimItWasMadeUnder` therefore works at
> chunk 64, 64.

### The others, with evidence rather than suspicion

The test the handover applied to `PoiManager` — does the name appear anywhere in `tessera/` or
`patches/` — applied to every level-wide mutable structure reachable from `Mob.serverAiStep`:

| structure | the shared thing | reached from AI by | in `tessera/` or `patches/` |
|---|---|---|---|
| **`StructureCheck`** | `Long2ObjectOpenHashMap loadedChunks` **and** `HashMap featureChecks`, both mutated **on the read path** (`computeIfAbsent`, `StructureCheck.java:89`) | `Cat.java:344` — `structureManager().getStructureWithPieceAt` in cat AI; also every monster spawn rule that asks about a fortress or hut | **no** |
| **`Raids`** | `Map<Integer, Raid> raidMap = Maps.newHashMap()` — a plain `HashMap` | four villager brain behaviours (`SetRaidStatus`, `ReactToBell`, `ResetRaidStatus`, `CelebrateVillagersSurvivedRaid`) plus `Villager.java:299` | **no** |
| `GameEventDispatcher` | per-section listener registries, posted to by **every entity that moves** | any mob action that raises a game event | **no** |
| `EndDragonFight` | level-wide fight state mutated from `EnderDragon`'s own AI | dragon AI | **no** |
| `LevelTicks` | `Long2ObjectOpenHashMap allContainers` **and** `Long2LongOpenHashMap nextTickForContainer`, the second written from `schedule()` on workers | any AI that schedules a block tick | **guarded — and pointed at the wrong question** |

> **Three of the five are repaired in §4r.** `GameEventDispatcher` and `EndDragonFight` are not, and
> neither has been measured.

**`StructureCheck` is the worst of them and may be worse than `PoiManager`.** It is a cache that
*writes while being read*: `computeIfAbsent` on a `HashMap` from two threads is the textbook
corruption, and unlike the POI graph there is no bounded propagation radius to argue safety from —
a structure lookup can be about ground anywhere.

**`LevelTicks` is the same mistake as `ensureOwned(Level)`, a second time.** It *has* a check —
`ensureOwnedByTickThread("scheduled tick at", pos)` — and that check asks whether the thread holds
*any* region, which every worker does. It passes by construction. The structure it protects is
level-wide and it is read from workers. A check that cannot fail is the failure mode this document
names in §3 of TESSERA.md, and this is now the second instance found in one evening.

### What this list is and is not

It is **one pass over the fields of `ServerLevel`**, filtered by whether mob AI can reach them. It is
not exhaustive: mod-added level-wide state is out of scope entirely, and NeoForge's own capability
and event machinery has not been walked. **Nothing here has been measured** — each row is a code path
and a grep, which is exactly the evidence `PoiManager` had before somebody's server produced a stack
trace.

The order to take them in is severity of the mutation, not of the symptom: `StructureCheck` writes on
its read path, `Raids` mutates a `HashMap`, `LevelTicks` only reads one. That order will change if a
run disagrees with it.

---

## 4q. The measurement, and the repair it chose — 2026-08-06, build 21.1.322

### The run

Two villages 3 200 blocks apart — 25 partition sections, far past any merge radius — on the ATM10
sandbox with 451 mods. Each site: a bell, twelve workstations, twelve beds, twelve villagers to query
them and twelve zombies, because `MoveThroughVillageGoal` lives on `Zombie` and `Raider` and **every
synthetic load this project ever ran used cows**. Both sites force-loaded, so both regions hold
ticking entities and the barrier has something to dispatch.

```
Level-wide state: 5 327 649 of 5 631 758 checks   in claim: 5 327 649   outside: 0
Violations:       0 of 47 943 checks
Regions: 10   Barriers: 7 086 over 14 172 tasks   parallelism 1.20   MSPT 9.7 (avg 15.2)
```

At shutdown: **5 545 454 in claim, 0 outside.**

**Ninety-five per cent of every POI check was a worker touching level-wide state.** This was never a
rare race; it is the steady state of any server with villagers on it. And in five and a half million
accesses, **not one named ground the calling worker did not already own.**

The ownership counters read `0 of 47 943` throughout — §6a's point, live: the old instrument was
clean while the new one counted five million hazards, because they answer different questions.

### What the number chose

The merge radius held: POI distance propagates six vanilla sections, 96 blocks, and a region owns
everything within 128 of what it holds. So the contents are **already partitioned** and the workers
collide on the container, not the data. That rules out the inbox — nothing has to be posted — and
picks the smallest repair that is actually correct:

| structure | repair | why that one |
|---|---|---|
| `SectionStorage.storage` | `ConcurrentLong2ObjectMap` | 5.5 M accesses and a blocking disk read inside `getOrLoad`; a lock here would serialise every worker behind one `readColumn`. The declared type stays `Long2ObjectMap`, so no descriptor moves — `PatchedFieldSignatureTest` is the thing that says so |
| `SectionStorage.dirty` | a monitor | its declared type is the concrete `LongLinkedOpenHashSet`, so the implementation cannot be swapped without a descriptor change. It is also cold: it moves only when a POI block is placed or broken |
| `PoiManager.DistanceTracker` | a monitor | **a concurrent container cannot fix this one.** It is not storage, it is a fixed-point computation over a levelled priority queue: two threads inside `runUpdates` interleave the algorithm, not merely the map it writes to |

**Yes, that is a lock on an AI path, and the handover said not to build one before the counter stood.
The counter stands.** It is affordable for a reason the measurement gives: the hot path — 5.5 M
storage accesses — does not take it. Only mobs that ask about villages reach the tracker. Nothing
inside either lock blocks or takes the other, so there is no order to get wrong, which is the
objection to locks this architecture was built around.

### The check changed meaning, and that is the point

`requireLevelWideClaim(structure, section)` became `requireOwnSection(structure, section)`. Before the
measurement every worker access was reported, because nobody knew whether they were disjoint. Now an
access to the caller's own section is **a bounded exception being exercised** — counted, not reported
— and an access *outside* the claim is a violation, because that is the exact moment the concurrency
argument stops holding and a concurrent map stops being enough.

So the counter that proved the defect is now the counter that proves the repair's premise still holds,
and it will fire the day it stops. That is the difference between a fix and a fix with a witness.

### The A/B, and what it is not allowed to claim

Same world, same script, same two sites, mobs cleared before the second run so the load was not
doubled:

| | before | after |
|---|---|---|
| **level-wide violations** | **5 545 454** | **0** |
| level-wide checks | 5 859 321 | 4 914 726 |
| accesses in claim | 5 545 454 | 4 252 001 |
| accesses outside claim | 0 | 0 |
| ownership violations | 0 of 48 090 | 0 of 27 970 |

**The millions of in-claim accesses are the half that matters.** Zero violations beside zero checks
would mean the paths stopped being reached; zero beside 4.9 million means they were reached and
permitted. That distinction is the whole of §3 in TESSERA.md and it is why the counter was built as a
pair before the repair was written.

**`parallelism` read 1.20 before and 1.71 after, and MSPT 9.7 against 7.2. Neither number is
attributable to this change.** The first run generated the terrain at both sites and the second ran
on ground that was already there. The loads are not equal, so the performance columns are not an A/B
— they are two different runs, and saying otherwise would be the fifteenth premise in this document
that was right about a symptom and wrong about its cause. What the lock costs is unmeasured.

### GC, measured for the first time in this project

Same run, `-Xlog:gc*`. It has never been recorded here, and three zero-allocation redesigns were
proposed against that absence:

| | boot (loading 451 mods) | steady state |
|---|---|---|
| pauses | 164 | 11 in 227 s |
| p50 / max | 13.2 ms / 108.7 ms | 16.3 ms / **770.8 ms** |
| share of wall time | 1.41 % | **0.40 %** |
| allocation reclaimed | ~507 MB/s | ~61 MB/s |

**Throughput is not the problem: 0.40 % of wall time.** One pause is: a single **Full GC of 770 ms**,
which is fifteen ticks lost in one stall, and it happened in both runs. So the GC question here is a
*pause* question and not an *allocation* question — which is exactly the distinction a
zero-allocation redesign would not address. The first thing to try costs no code: a collector and
heap setting, measured against this baseline.

### What this does not fix

- **The other four (§4p).** Three of them are repaired in §4r.
- **`parallel=false` is still the honest default** until the list in §4p is empty, not because POI is
  still broken but because nobody has measured what else is like it.

---

## 4r. The other three — 2026-08-07, build 21.1.323

`StructureCheck`, `Raids` and `LevelTicks`. Same method as §4q: a check that can fail, a container
that can be shared, and a counter that says which of the two the safety rests on.

### `StructureCheck` — the worst of them, and it is not the one that crashed

It is a cache that **writes on its read path**. `checkStart` does a nested `computeIfAbsent` on two
level-wide maps, and it is reached from `Cat.java:344` and from every monster spawn rule that asks
whether a chunk holds a fortress. `computeIfAbsent` on a `HashMap` from two workers is the textbook
corruption, and **unlike POI there is no bounded propagation radius to argue safety from** — a
structure lookup can be about ground anywhere.

Three separate things had to be closed, and only the first is the obvious one:

1. `loadedChunks` and `featureChecks` become concurrent, keeping vanilla's declared types.
2. **A concurrent outer map does not make an inner `computeIfAbsent` safe.** The
   `Long2BooleanOpenHashMap` inside `featureChecks` is created by `checkStart` and swept by
   `storeFullResults`; both now take its own monitor.
3. **`compute` being atomic protects the map slot, not the object in it.** `incrementReference`
   mutated the published `Object2IntOpenHashMap` in place while `checkStructureInfo` read it under no
   lock at all. It is now copy-on-write, so a reader sees the old map or the new one and never one
   mid-resize.

### `Raids` — the container cannot be partitioned, the entries can

`raidMap` is keyed by raid id, not by position, so no amount of merge-radius argument partitions the
map. It becomes concurrent, which covers walking it. The raid *handed back* is a shared mutable
object, and that is what the check is pointed at: `ServerLevel.getRaidAt` searches **9216 — 96 blocks
squared** — and a partition section is 128 blocks with a merge radius of one, so a raid close enough
to be returned is centred on ground the caller already owns. The same argument POI satisfied
5 545 454 times, and it gets the same counter rather than the same assumption.

### `LevelTicks` — a check that could not fail

```java
Tessera.ensureOwnedByTickThread("scheduled tick at", pos);   // asks: do I hold ANY region?
```

Every worker holds one. **This is the `ensureOwned(Level)` mistake a second time**, and it had been
sitting on the scheduled-tick path for as long as the POI defect sat unguarded. It now asks about the
chunk being scheduled. Both level-wide maps underneath — `allContainers` and, the one actually
written from workers, `nextTickForContainer` — are concurrent.

### The wrapper broke the world in the first tick, which is the good outcome

`ConcurrentLong2LongMap` built its iterators out of a stream. Streams have no `remove`, and
`LevelTicks.sortContainersToTick` walks that map removing as it goes:

```
java.lang.UnsupportedOperationException: remove
  at ObjectIterators$IteratorWrapper.remove
  at LevelTicks.sortContainersToTick ... at ServerLevel.tick
```

**A container that replaces a vanilla one has to support what vanilla did with it, and "it compiles"
does not check that.** The failure was loud and immediate; the alternative — a wrapper that silently
kept the entry — would have left chunks queued for servicing forever with nothing reporting it. Both
maps now wrap `ConcurrentHashMap`'s own iterator, and `ConcurrentPrimitiveMapTest` covers removal,
the default return value, and `compute` atomicity across sixteen threads.

### The counters now name the structure

Six structures shared one total, and a total cannot tell "no violations" from "never reached": a run
where five million clean accesses all came from POI storage reads exactly like one where
`StructureCheck` was exercised as well, and those justify different confidence. Every check now
records under its own name and the shutdown summary lists them. **A structure missing from that list
is one nothing reached.**

### And it caught me on its first run

```
level-wide 'POI section storage':        5 507 553 access(es)
level-wide 'POI storage tick':             106 981
level-wide 'entity section bookkeeping':   106 930
level-wide 'POI distance graph':            31 362
level-wide 'scheduled tick queue':           2 597
no violations across 5 755 423 check(s) over 5 structure(s)
```

**`structure check cache` and `raid` are not in that list.** Not zero — absent. Nothing reached them
in five minutes of two villages, twenty-four villagers, twenty-four zombies and natural spawning on.

Without the breakdown this run would have been reported as "5.7 million checks, zero violations,
five structures clean", and **two of the three repairs in this section would have been entirely
unexercised behind that sentence.** It is the third time in one session that this project's own rule
— pair every counter with the counter that proves it means what its name says — has caught something
that reads exactly like success.

| | repaired | exercised under load |
|---|---|---|
| `PoiManager` (four doors) | yes | **yes** — 5 538 915 accesses |
| `LevelTicks` | yes | **yes** — 2 597 accesses |
| `StructureCheck` | yes | **no** |
| `Raids` | yes | **no** |

Why, and both are harness limits rather than repair limits. `checkStart` is only entered when a chunk
has no cached structure info, and this world's ground was already generated — `onStructureLoad`
populates that cache on the server thread during chunk load, not from a worker. `Raids` needs a raid,
and a raid needs a player carrying Bad Omen into a village; there is no player in this harness. **A
run that would exercise both needs fresh chunk generation under a moving player, and a client.** That
is the same missing ingredient as the piston machine.

---

## 4j. Where this session ended, and what to pick up

**Session of 2026-08-02.** Four defects found and fixed, both migration counters driven from zero,
the first tick profiler, and the first two-player run.

### Closed

- `merged` / `splitMoves` — **3 636 each** over 404 unattended cycles (§4d, §4e). The last open point
  of Phase 3.
- The partition membership predicate (§4e) and the ticker adoption that followed a stale list onto
  released ground (§4e).
- The tracker shadow with **two overlapping views**: 533 586 comparisons, 0 divergences (§4i).

### Open, in the order worth doing

> **Superseded by §4k (2026-08-06).** Item 1 is done and answered; item 4's premise turned out to
> hold only for a run with almost no entity load. The current order is below.

1. ~~**Separate the barrier's waiting from its pumping.**~~ **Done, §4k.** `pumpShare` is 0.8 % under
   220 718 pumped tasks, so 0.61 was waiting. The ambiguity is gone.
2. **A long run with real players** — hours, not minutes. Still open: the longest is now 35 minutes
   (§4k), not five, and it was two players with only one of them moving. Every defect this project
   has paid for was slow.
3. **The spawn-delivery violations.** One to nineteen per run against millions of checks. Two runs
   disagree about their cause and every exit from `postIfForeign` is now counted, so the next
   occurrence attributes itself. Do not build a fix before it does — a retry was written for this and
   deleted when it turned out it could never fire.
4. ~~**`chunkWork` is the largest phase.**~~ **Not in general.** It led at 25.6 s against 14.6 s in
   §4i, a run whose regions held about a millisecond of entity work each. Under real entity load the
   order reverses hard: **entities 71.6 s against chunkWork 16.9 s** (§4k). The ranking is a property
   of the load, not of the engine, and anyone optimising here must first say which load profile they
   are optimising for.

### The order that replaces it

> Items 1 and 2 are **done and closed by §4l**, and item 2 is closed by being retired rather than
> built. Left here because a handover that deletes what it once believed cannot show how it learned.

1. ~~**Attribute the 3–8 ms queue latency.**~~ **Done, §4l.** It was neither queue latency nor hidden
   work: `parkNanos(50 us)` was returning after the host's 15.6 ms scheduling quantum.
2. ~~**Then, if the latency is irreducible, an adaptive dispatcher.**~~ **Retired unbuilt.** With the
   park fixed, the lowest load this harness can produce reads `parallelism` 1.00 and everything above
   it gains. There is no load where dispatching loses, so a serial fast path would save nothing.
3. **A long run with real players**, both of them moving. Still open, and now the largest gap.

### Open, in the order worth doing

1. **Measure Tessera on Linux.** The 92 % barrier reduction is a Windows timer-resolution result and
   nobody has ever run this engine on the platform most servers use. The gain there will be smaller
   and the baseline better; both numbers are unknown.
2. **Explain the non-monotonic curve** — `parallelism` peaks at 2.36 and falls to 1.75 under heavier
   load (§4l). Region imbalance is the suspect. A harness that varies work per region *without*
   varying how many regions hold entities is what would settle it, and neither crossover run had one.
3. **The spawn violations — now attributed, and to a third mechanism (§4m).** The stack trace from
   the fifty-minute run names a scheduled block tick, not a spawn: a growing plant destroys itself,
   `dropResources` spawns the item, and the block is outside the claim the server thread held.
   §4a said teleporting, §4g said the delivery path, and this is neither. **The next step is a
   counter at the chunk-work bucketing site** — did the ground change hands between a scheduled tick
   being bucketed and running? — and not a repair. Three known doors and no fix is still the right
   position.
4. **Re-read the ATM10 sandbox.** Every modpack measurement in this document was taken through the
   14.7 ms park. None of them is wrong, but all of them are pessimistic by an unknown amount.

### What not to do

Eleven optimisations were proposed over two rounds; five had premises that do not hold for 1.21.1 or
for this codebase (§4f). The twelfth — that the dispatcher's own overhead is what makes small servers
slow — is measured at **12 us per barrier** and was never the problem. The thirteenth was the
adaptive dispatcher, and it was right about the symptom and wrong about the cause.

**The pattern is worth naming: four of those thirteen aimed at something real that turned out to be
somewhere else.** Every one of them would have been built if a measurement had not been demanded
first.

---

## 5. Console UX

`TesseraConsole` prints the boot banner, the ready block, and owns the palette: **green** normal,
**yellow** warning, **red** error, **white on red** for what ends the server.

It writes to `System.out`, **not** through log4j. Colour routed through the logger lands in
`latest.log` too, and a log file full of escape sequences is worse to read than an uncoloured one.
Colour is emitted only when `System.console() != null` — piping to a file or running under a panel
produces plain text. Force off with `-Dneoforge.tessera.ansi=false`.

Records — counters, violations, partitions — still go through the logger, uncoloured, because that is
what someone reads afterwards.

---

## 6. The optimizer guard

Scans the loading mod list at boot and **refuses to start**, naming each mod, what it replaces, and
the exact line that neutralises it. It does not rename anyone's jars.

Blacklist: `lithium`, `radium`, `canary`, `c2me` (and its modules), `krypton`, `vmp`, `modernfix`,
`aiimprovements`, `aitweaks`. Entries are marked **MEASURED** or **PRECAUTIONARY** — only Lithium and
C2ME have been observed interfering, and saying otherwise costs the guard its credibility the first
time it is wrong.

```
-Dneoforge.tessera.allowOptimizers=modernfix,aiimprovements   permit exactly these
-Dneoforge.tessera.allowOptimizers=true                       permit everything, now and in future
```

Prefer the per-mod form. There is a second kind of message, `overrideRequirement`: what is still
**mandatory** after choosing to ignore the refusal. Lithium and its forks carry one —
`mixin.entity.inactive_navigations=false` — because Tessera implements active-navigation tracking
natively as of §3 and two implementations disagree about which mobs are pathing.

`aiimprovements` was added only after ATM10 loaded it silently: the list had `aitweaks`, the mod is
`aiimprovements`. **The blacklist is the weaker half and it only ever catches ids somebody wrote
down.** The verifier in §1 is the half that does not go stale.

---

## 7. Where things are

| | |
|---|---|
| Fork (all engine work) | `C:\Users\Admin\IdeaProjects\ServerEngine-NeoForge`, branch `server-engine/stage-0` |
| Companion mod | `Server Engine 1.21.1 Neoforge`, worktree `tessera-phase-3-onboarding-158143` |
| Clean room (no mods) | `C:\Users\Admin\IdeaProjects\ServerEngine-Cleanroom` |
| **ATM10 sandbox** | `C:\Users\Admin\Desktop\TESSERA_TEST_ENV` — `sync_test_env.bat`/`.sh` in the fork root, or `sync.bat` in the sandbox |
| Release package | `C:\Users\Admin\Desktop\TESSERA Engine` |

`sync_test_env` copies the newest build into the sandbox and reinstalls it. `mods/`, `config/`,
`world/` and `user_jvm_args.txt` survive. The companion path is **hardcoded** to the worktree above,
because that worktree is renamed every slice and pointing the sync at a stale one is how half a
change silently misses a test run.

> **`libraries/` is not ours.** It holds vanilla Minecraft, the ModLauncher, FML and every third
> party library the installer downloaded. An earlier version of the script deleted the whole tree
> "to avoid stale artifacts" and took Minecraft with it; the server then failed at mod sorting with
> `Mod ID: 'minecraft' ... Actual version: '[MISSING]'`, which reads like a mod conflict and is not
> one. The only thing that can go stale is our engine, in
> `libraries/net/neoforged/neoforge/<version>/`, so the prune is scoped there and runs **only after**
> the installer exits 0 and vanilla jars are confirmed present. The installer's output is no longer
> swallowed either — it had been sent to nul, so a failed install looked exactly like a good one.

**Build needs JDK 21** — `JAVA_HOME` points at 25 and Gradle 8.13 will not run on it. Override per
invocation, never globally.

Task order: `:neoforge:compileJava` → `:neoforge:genPatches` → `applyAllFormatting` →
`:tests:junitTest` → `:tests:runGameTestServer` → `:neoforge:installerJar`.

---

## 8. What is proven, and what is not

| | |
|---|---|
| Ownership under parallel load | **proven** — 4.4 M checks, 0 violations, 11.9 M owned chunk reads, 0 foreign |
| Ownership under ATM10 + parallel | **proven, and this is the strong one** — 1 912 969 checks, **0 violations**, 139 077 215 owned chunk reads against 222 foreign, 6 467 barriers over 18 824 region tasks, 9 regions, 23 workers, 451 mods |
| Cross-region inbox delivery | **proven** — 276 250 posted, 276 250 delivered |
| Navigation routing and pre-filter | **proven**, and the pre-filter is justified by measurement |
| Spawn routing reached at all | **proven** — 2 704 spawns classified through the call site |
| Spawn routing actually routing | **never fired**, and §4a shows the spawner cannot make it fire |
| Soak with the corridor in the programme | **400 cycles / 53.5 min** — 15 549 barriers, 156 M owned reads, 0 foreign, 0 violations of 129 838 checks, 0 defects, 0 divergences, 0 log findings (§4d) |
| Soak, unattended over RCON | **200 cycles / 105 min** — 6.19 G owned chunk reads, 25 030 foreign, 121 715 barriers over 694 652 region tasks, ~150 000 TNT, 200 merge/split churns, **0 violations of 1 616 902 checks**, 0 unowned ticks, 0 findings. Harness in `scratchpad/soak.py` |
| Watcher index migration | **proven, and soaked** — 3 636 merged and 3 636 split moves over 404 unattended cycles, exactly 9 per split, 404 retirements for 404 releases, partition back to its starting shape every time (§4d, §4e) |
| Tracker shadow agreement | **proven** — 367 386 comparisons agreed, 0 divergences, across two merge/split cycles that moved the index under it (§4e) |
| Tracker shadow, two players, a whole session | **proven, and this is the strongest one** — **966 508 comparisons, 0 divergences**, 701 transitions, 227 retirements, 4 real splits with 0 deferred, across chunk generation under movement (§4k) |
| What the barrier's wall time is made of | **proven** — pump, probe, parked and a named residual, summing to the whole. 220 718 pumped tasks cost **0.8 %** of it, so §4i's 0.61 was waiting rather than hidden chunk work (§4k) |
| Where dispatch starts paying for itself | **measured, with a stated uncertainty** — about **5 ms of entity CPU per region per tick**; below it this engine is slower than serial. The 3–8 ms queue latency is unattributed, so this is a range, not a constant (§4k) |
| The dispatcher's own overhead | **proven small** — 12 us per barrier, flat with load. It is not what makes small servers slow (§4k) |
| Partition membership predicate | **fixed 2026-08-01** — admission and release now both key on full status; before that a holder outlived `FULL` by eleven levels and no section with a loaded neighbour could retire (§4e) |
| Ground re-adopted by the tick loop | **fixed 2026-08-01** — bucketing adopted ground for block entities vanilla was already skipping; it now asks vanilla's own `shouldTickBlocksAt` first (§4e) |
| ATM10 (451 mods) | boots, runs 15 minutes under load, shuts down clean; verifier reports 17 sites, 0 deleted |
| Piston machines across a region border | untested, needs a real client |

## 9. Method, in three lines

1. Decide the state's **nature** first — it picks the mechanism.
2. Write the test before trusting a server run, **and check it fails against the old behaviour**.
   Every slice that skipped this shipped a defect.
3. **A green run with a silent detector is worth nothing.** Pair every counter with the counter that
   would prove it means what its name says.
