# Handover — Regionised Server Engine (NeoForge 1.21.1 fork)

Written for a fresh instance picking up this work. Facts only; where something is unproven it says so.

Supersedes the previous handover, whose assignment (Slice 14) is complete.

---

## 0. Where things are

| | |
|---|---|
| Fork (all work lives here) | `C:\Users\Admin\IdeaProjects\ServerEngine-NeoForge`, branch `server-engine/stage-0` |
| Companion mod | `C:\Users\Admin\IdeaProjects\Server Engine 1.21.1 Neoforge` — config/commands/telemetry, **and since Phase 5 the C2ME compat shims** (see §5) |
| Clean room (no mods) | `C:\Users\Admin\IdeaProjects\ServerEngine-Cleanroom` |
| Modpack (212 mod files) | `C:\Users\Admin\IdeaProjects\ServerEngine-Inventory` |

**Build requires JDK 21.** `JAVA_HOME` points at LibericaJDK-25 and Gradle 8.13 will not run on it. Override per invocation, never globally (~40 other projects expect 25):

```bash
export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-21.0.9.10-hotspot"
```

**Task order matters.** `genPatches` must run *before* `applyAllFormatting`, or the formatter checks stale patches and fails misleadingly:

```
:neoforge:compileJava → :neoforge:genPatches → applyAllFormatting → :tests:junitTest
→ :tests:runGameTestServer → :neoforge:installerJar :neoforge:universalJar
```

**`setup` destroys unsaved edits** to `projects/neoforge/src/main/java`. Always `genPatches` first.

**Deployment trap.** The NeoForge version increments on every build (now at `21.1.252`). Never hard-code it:

```bash
rm -rf libraries                                       # a stale artifact reproduces the bug you just fixed
INST=$(ls -t .../build/libs/*installer.jar | head -1)  # newest, not a fixed name
```

Verify the patch *ran*, not that it compiled — `javap -c` on the deployed class. That is how the block-event body and the sub-tick counter were confirmed, and it is not optional in this project.

If `rm -rf libraries` reports "Device or resource busy", a crashed server JVM is still holding the jars. Find it with `Get-Process java` and kill it before redeploying.

---

## 1. Architecture rules

### Rebase discipline
Engine logic lives in `src/main/java/net/neoforged/neoforge/serverengine/` (root project, **not** patched, compiled into the same unit as Minecraft). It costs nothing on upstream rebases. Only call sites go into `patches/`.

### Mixin compatibility — the two hard rules

**1. The compatibility surface is the INVOKE instructions inside the method body, not the signature.**
Vanilla loops stay verbatim, in place; change only the collection they iterate. Adding an overload *is* moving the body. Prefer new method names over changing existing ones, and post-construction setters over constructor parameters. Crashes caused by ignoring this: Lithium's `@Redirect` on `shouldTickBlocksAt` inside `Level.tickBlockEntities`; NetherPortalFix's injection into `NetherPortalBlock.getExitPortal`.

**2. There are no private fields when mixins are in the room.**
`@Shadow` and `@Accessor` reach *any* field and match on the **descriptor**. Changing a declared type — even on a `private final` field — is an `InvalidAccessorException` at class load in every mod that reads it. Slice 14.5 changed `ChunkMap.entityMap` from `Int2ObjectMap` to `Map` reasoning "private, so no compatibility surface", and a modpack boot died in 40 seconds: Create: Steam 'n' Rails and Powergrid both hold `@Accessor getEntityMap()Lit/…/Int2ObjectMap;`. Deleting a field is the same mistake in its other form.

**`PatchedFieldSignatureTest` now enforces this.** It reads `patches/`, compares every field declaration a patch removes against the one it adds, on the **erased type and the modifiers** — which is what a descriptor is made of. NeoForge's own re-generifying (`Int2ObjectMap<EnderDragonPart>` → `Int2ObjectMap<PartEntity<?>>`) erases identically and passes. Six pre-existing upstream changes are allowlisted with the verification that their patch files predate this fork's first commit. **Nothing of ours belongs on that allowlist**, and "it is private" is explicitly not an accepted reason.

The correct fix when concurrency is needed: keep the declared type, move the concurrency into the *instance*. See `ConcurrentInt2ObjectMap`, `ConcurrentAppendList`, `RegionDispatchingList`, `CapturedBlockSnapshotList`, `RegionizedLevelRandom`.

### Ownership
- A thread either **is** a `TickThread` holding a claim covering the state, or it may not touch it. The type is the credential.
- Claims nest by containment only: global ⊃ level-wide ⊃ sectioned.
- **No shared locks on hot paths.** Sharing is removed, not arbitrated — except where the state's nature forbids partitioning (see §2).
- Cross-region interaction is message passing only (`RegionInbox`).
- Merge/split happen only in the global phase, with no region ticking.
- **Never swallow exceptions.** A failing region task fails the barrier.

### Method that works
1. Decide the **lifetime/nature** first — it decides the mechanism (§2).
2. Write the unit test before trusting a server run, and **check it fails against the old behaviour**. Every slice since 14.5 did this; each time, the counter-check found the test was real. A test that has never been red proves nothing.
3. Verify the artifact deployed, and that the patch executed.

---

## 2. The state taxonomy (the blueprint — Slice 12 catalogue, closed)

The mechanism follows from what the state *is*:

| Nature | Mechanism | Members |
|---|---|---|
| **tick-local** (empty between calls) | per-thread (`RegionizedData`) | neighbour updater, block-snapshot capture, `Block.capturedDrops`, pending BE tickers |
| **region-lifetime, position-keyed** | `RegionizedState` + real migration | block events, entity section index |
| — of those, *caches* | `RegionizedState`, migration = discard | `PathTypeCache` |
| — of those, *placeless* | `RegionizedState`, migration = deliberate no-op | per-region RNG, sub-tick counter |
| **identity-keyed** (by id/uuid) | stays shared, made lock-free | `EntityLookup`, `ChunkMap.entityMap`, `EntityTickList`, `knownUuids`, `navigatingMobs`, `dragonParts` |
| **persistent** (`SavedData`) | stays shared, one bounded lock | `RandomSequences` |

Why identity-keyed state is not partitioned: ownership can split anything keyed by *position*, because a region is an area. `getEntity(id)` must answer for the whole level from any thread — a region-bounded answer would not be narrower, it would be wrong. Deferring the writes fails too: `addNewEntity` decides accept-or-reject from the index and the caller acts immediately, which is the predecessor PoC's write-buffer failure.

Why the one lock exists: a random sequence is persisted so loot cannot be re-rolled by restarting. Partitioning would make a region split — something a player causes by walking — a way to re-roll loot. The lock is on the sequence's own generator, so contention is per sequence id; the critical section is a leaf call with no mod code and no world access; it is not on the tick path.

---

## 3. Status quo

### Stage 1 (clean room) — complete

Global barrier: regions tick in parallel within a tick, the tick does not advance until all are done, level-wide phases run with no region in flight. Independent region clocks (Folia's Stage 2) are deliberately not implemented.

Off unless enabled: `-Dneoforge.serverengine.parallel=true` (workers = cores − 1 = 23 here). Ownership: `-Dneoforge.serverengine.ownership=OFF|LOG|STRICT`, default `LOG`.

Last clean-room run (Slice 14b, five different stimuli across the slices all clean):

```
4m59s under load, stopped cleanly, 0 crashes
0 ownership violations across 3 256 782 checks
1 337 090 542 owned chunk reads direct, 5 foreign hand-offs
4438 barriers over 13 314 region tasks, 54 813 region ticks, 0 on unowned ground
```

Sequential regression: **137 JUnit tests, 0 failures**; **154/154 required gametests**. One optional gametest failure (`testFeatureGating`) is upstream NeoForge's own and predates all of this.

### Phase 5 (modpack) — in progress

213 mod files (212 + the companion mod), build 21.1.254, `STRICT` + `parallel`. **The modpack boots and runs under load**: `Done (2.8s)`, 23 region workers, C2ME's own workers alongside, no failed injections, no crash across a 13m30s run. Telemetry in §6.

Commits: `f1342a5a6` (handover rewrite) on top of `31bdf7911` (signature test + descriptor rollback) … `b28aa0cb3` (14a). **The Phase 5 work in §5 is uncommitted** in both repos — the fork has `ServerEngine.java` plus `AsyncCatcherCompatTest`, the companion mod has the shims, its build wiring and `libs/`.

**Deployed artifact is 21.1.254**, the build the §6 numbers were measured on. Source has drifted by exactly one additive change since: a `claimsChunk(ResourceKey<Level>, int, int)` overload used only by the test. No path the run exercises differs, but the next build will be 21.1.255 — redeploy before reading new numbers.

**The modpack is back in its natural state.** The load-run harness settings were reverted after the §6 measurement, by decision, so later save and performance tests are not distorted: LagShield re-enabled, `max-tick-time` back to 60000, `spawnChunkRadius` back to vanilla's 2, all forceload tickets cleared in all three dimensions. `config/c2me.toml` was tested and restored unchanged. **`config/lithium.properties` keeps `mixin.world.chunk_access=false`** — that is the §4 fix, not harness tuning, and it must stay. To re-run a load test, re-apply the recipe in §6; do not assume the settings are still in place.

---

## 4. The Lithium bypass — found and fixed

`ServerChunkCache.getChunk` carries the region-ownership fast path: a worker reading a chunk its own region owns answers from `getVisibleChunkIfPresent` directly, because handing it to the server thread deadlocks (that thread is parked at the barrier waiting for this worker).

**Lithium deleted it.** `net.caffeinemc.mods.lithium.mixin.world.chunk_access.ServerChunkCacheMixin` holds:

```java
@Overwrite
public ChunkAccess getChunk(int, int, ChunkStatus, boolean)
```

An `@Overwrite` replaces the whole method, splitting it into `@Unique getChunkOffThread` / `getChunkBlocking` with Lithium's own chunk cache. Measured as **literally zero owned chunk reads** in a modpack boot where the clean room produces ~1.3 G. No injection point survives an overwritten method, and a second `@Overwrite` would be a mixin conflict.

Fixed through Lithium's own supported switch, in `ServerEngine-Inventory/config/lithium.properties`:

```properties
mixin.world.chunk_access=false
```

Confirmed in the boot log: `Force-disabling mixin 'world.chunk_access.ServerChunkCacheMixin'`. What is given up is Lithium's chunk cache; the engine has its own (`OwnedChunkCache`), bound to the region claim rather than the thread. Backup at `config/lithium.properties.bak`.

**It did not restore the telemetry on its own.** The Lithium diagnosis was correct but incomplete: a second, independent bypass of the same method was still in place. See §5.

---

## 5. C2ME — resolved, and there were two of them

### 5a. The crash: `preventAsyncEntityUnload`

The modpack used to boot and die 28 seconds later:

```
java.util.ConcurrentModificationException: Async entity unload
  at ChunkMap.handler$zhf000$c2me_fixes_general_threading_issues$preventAsyncEntityUnload
  at ChunkMap.removeEntity
  at ServerChunkCache.removeEntity
  at ServerLevel$EntityCallbacks.onTrackingEnd
  at PersistentEntitySectionManager.stopTracking
```

C2ME injects a thread assertion into `ChunkMap.removeEntity` that throws when the caller is not the server thread. An entity despawning on a region worker trips it. Our region threads are legal and hold the claim covering that entity; C2ME has no way to know that.

**Read the whole cause chain in this pack.** The real cause sat three `Caused by` deep: **Neruina** intercepts ticking-entity errors and throws while handling them, so the top of the trace names Neruina and says nothing useful.

**Not configurable.** `[fixes]` in `c2me.toml` exposes only `enforceSafeWorldRandomAccess`; the `asynccatchers` package has no switch. Verified from the module's own `mixins.json` and config classes, not guessed.

**Fixed by widening the assertion, not deleting it.** The check compiles to `if (!this.mainThreadExecutor.isSameThread()) throw`. A `@ModifyExpressionValue` on that `isSameThread()` call returns `original || ServerEngine.vouchesForAsyncAccess()`, so a thread carrying a region claim passes and *everything else still throws, at C2ME's call site, with C2ME's message*. Disabling the catcher would have unpoliced every genuinely unsafe thread in a 212-mod pack.

Why a claim is enough and a *covering* claim is not the right question: `removeEntity` mutates `ChunkMap.entityMap`, which is keyed by entity id and level-wide by construction — Slice 14.5 made it lock-free precisely because ownership cannot partition it. What makes the mutation safe is that the caller is a tick thread under the region model at all, not which ground it owns. That is §2's identity-keyed row, applied.

### 5b. The silent one: `shortcutGetChunk`

This is the finding that mattered, and nothing was failing — which is what made it expensive.

`c2me-rewrites-chunk-system`'s `MixinServerChunkManager` injects at the **head** of `ServerChunkCache.getChunk`:

```java
if (Thread.currentThread() != this.mainThread) {
    ChunkHolder holder = getVisibleChunkIfPresent(...);
    if (holder != null) { ...; cir.setReturnValue(chunk); }   // cancels the method
}
```

Every region worker satisfies that condition, so for any resident chunk C2ME answers first and cancels the method before one line of the engine's fast path runs. Correct results, zero ownership checks, zero counters. A run with Lithium's competing `@Overwrite` already disabled and 6319 region ticks executed still reported **0 owned reads**.

Fixed with an `@Inject(cancellable = true)` at the head of *C2ME's handler*: for a chunk the caller owns, their handler is cancelled, the vanilla body runs, and the read goes back through ownership and gets counted. Every other off-thread read is left to C2ME untouched. Behaviour is equivalent — both read `getVisibleChunkIfPresent`; the engine's path is the more conservative, using `getChunkIfPresent` where C2ME calls `scheduleChunkGenerationTask`.

**Repeat the thread test inside the shim.** Injecting at the head of their handler puts you *before* their off-thread check, so without `@Shadow`ing `mainThread` and repeating it the shim also fires for the server thread, where the shortcut is inert anyway. The first build of this shim reported 11.6 M "reclaims" against 0 owned reads — a counter measuring nothing, which is the same class of mistake as a silent detector, only louder.

### Where the shims live

`Server Engine 1.21.1 Neoforge/src/main/java/.../mixin/compat/`, gated by `C2MECompatMixinPlugin` on the presence of the specific C2ME module each one targets, with `require = 1` so a C2ME update that renames a handler fails at class load instead of going quietly inert. They need **MixinSquared** (`@TargetHandler`, selector `@MixinSquared:Handler`) — C2ME JarJars it, so it is `compileOnly` from `libs/` and provided at runtime by C2ME itself. Priority 1500; C2ME inherits `mixinPriority: 1100` from its parent config, so ours applies after theirs, which is what makes the handlers exist to target.

The engine-side predicates (`vouchesForAsyncAccess`, `claimsChunk`, `reclaimsChunkShortcut`) live in `ServerEngine` — unpatched root source, so the policy costs nothing on rebases while only the shim is mod-specific. `AsyncCatcherCompatTest` covers them, and was checked red against the unwidened behaviour (4 of 6 fail).

Note that C2ME also ships `CheckedThreadLocalRandom` behind `enforceSafeWorldRandomAccess`, which will likely object to `Level.random` for the same reason. It has not fired yet. That one *is* configurable.

---

## 6. The positive control — restored

13m30s under load, 212 mods, `STRICT` + `parallel`, stopped cleanly:

```
1 174 574 owned chunk reads direct, 0 foreign hand-offs, 0 non-resident
1 174 039 chunk shortcuts reclaimed from C2ME
615 barriers over 1230 region tasks, 50 973 region ticks
0 ownership violations across 675 301 checks
```

Against the baseline this replaces — 0 owned reads, 0 barriers, 825 checks — and note the cross-check the two counters were built for: **reclaimed shortcuts track owned reads to within 535 of 1.17 M**. That is what makes the shim, rather than something incidental, the demonstrated cause of the reads coming back.

Sequential regression: **143 JUnit tests, 0 failures** (137 + the 6 new compat tests).

### What the harness cannot do, measured

Do not read the gap to the clean room's 1.24 G as an engine property. It is the rig, and three separate causes were isolated:

1. **With no players this pack keeps almost nothing resident.** A ring of single-block probe fills: `0,0` succeeds, **±64 and everything beyond fails** with "That position is not loaded". Vanilla `spawnChunkRadius` defaults to 2.
2. **`/forceload` registers tickets but barely materialises chunks.** 735 accumulated tickets, terrain generated on disk (`r.1.1.mca` present), still not loaded after minutes — and unchanged after clearing the backlog down to 16 requested chunks, and after disabling C2ME's `noTickViewDistance`. Unexplained; it is *specifically* forceload, because raising `spawnChunkRadius` does load ground (it blew the 60 s watchdog doing it).
3. **LagShield freezes mob AI and block entities by player proximity** (`beActivePlayerRange = 48.0`). With nobody online it throttles exactly the ticking being measured.

**The "unowned ground" scare was a counter defect, now closed.** A run reporting "107 550 entity/ticker ticks on unowned ground" against 50 973 region ticks looked like the partition had drifted away from the world C2ME was loading — it had not. `Bucket.enter()` and `Buckets.run()` fed *one* counter from two unrelated situations, and the whole figure was Lithium's placeless `<lithium_sleeping>` tickers, which cannot belong to a region because there is no ground to own. Split into `unownedTicks()` and `positionlessTickerTicks()`; measured since: **0 unowned entity ticks**, 108 319 placeless ticker ticks. Entity attribution goes through `ThreadedRegionizer.adopt`, which never returns null, and C2ME does fire `ChunkEvent.Load`/`Unload` itself — from `rewrites.chunksystem.common.fapi.LifecycleEventInvoker`, whose package name is misleading on NeoForge. No bridge is needed; if `unownedTicks()` ever climbs, the hole is in `adopt`, not in a missing event.

And one property that is the engine, not the rig: `RegionTickLoop.run()` dispatches to workers only when **≥2 regions hold entities in the same tick**. One contiguous loaded area is one region by construction and therefore single-threaded — the documented Stage 1 trade-off. A stimulus that populates a single blob measures nothing about parallelism no matter how heavy it is.

Working recipe, in `scratchpad/phase5_long.sh`: LagShield off, `max-tick-time=300000`, `gamerule spawnChunkRadius 10`, forceload two areas ≥256 blocks out (regions merge within 1 section = 8 chunks), **wait 6 minutes for loading**, then herds in the spawn blob *and* both remote areas, then churn. Detach the run with `nohup`; it outlives a 10-minute tool timeout.

### The 5a shim, proven in situ (2026-07-29)

`99 vouched, 0 refused`, `0` occurrences of "Async entity unload", `0` ownership violations across 676 076 checks, 113 barriers, 346 515 owned reads, clean stop. C2ME's catcher was reached from a region worker 99 times and answered 99 times; no illegitimate thread ever hit that path.

**How to reach it, because it is not the obvious way.** The original crash chain named Neruina, and Neruina is a red herring. The load-bearing line is `Entity.setRemoved` calling `levelCallback.onRemove` **synchronously, on the ticking thread** — Neruina's `killEntity` was merely one caller. So any entity that discards itself mid-tick takes the same path:

```
summon minecraft:item <x> 100 <z> {Item:{id:"minecraft:stone",Count:1b},Age:5990s}
```

expires ~10 ticks later and discards during its own tick. Volley those into every populated area each churn round. Two conditions, both mandatory: the volley must land in ground that is *entity-ticking*, and ≥2 regions must hold entities that tick, or `run()` never dispatches to a worker and every discard happens on the server thread. A first attempt with one remote area instead of two produced 240 expiring items, 0 barriers and 0 vouched — the stimulus was right and the ground was not.

They log as `Summoned new Stone`, not `Summoned new Item`.

**A green run with a silent detector is worth nothing.** Never read a null result from this setup without a positive control proving the detector fires.

---

## 7. Smaller open items

- **Lithium's `alloc/chunk_random`** `@Redirect`s the *call* to `getBlockRandomPos` in `tickChunk` and advances the shadowed `randValue` itself, so Slice 14c's per-region counter is inert under Lithium. No crash, just vanilla behaviour. Deferred by decision. A counter on `nextBlockRandomPosValue()` would make it measurable rather than inferred.
- **`ServerLevel.blockEvents`** is a real `ObjectLinkedOpenHashSet` again with the correct descriptor, but empty — events live in the region queues behind `serverEngineBlockEvents`. A mod that shadows it sees an empty set. None of the 210 scanned jars touches it. Full read fidelity would need a dispatching subclass over 57 methods.
- `RegionizedBlockEvents`' counters (cross-region enqueues, retire drops) exist but are not logged in the shutdown summary — one line in `ServerEngine`.
- One cross-region read remains in the clean room: `ServerChunkCache#getChunkNow`, single digits per run. Falls back correctly.
- Modpack world backed up at `world.pre-phase5.bak`; `user_jvm_args.txt.bak` holds the pre-Phase-5 flags.
