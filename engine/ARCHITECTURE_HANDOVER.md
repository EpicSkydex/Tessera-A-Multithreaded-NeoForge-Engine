# Architecture handover — regionised server engine (NeoForge 1.21.1 fork)

Written for whoever picks this up next. Facts and measurements; where something is unproven it says
so. Build and deployment details are in [handover_context.md](handover_context.md); mod-author
guidance is in [COMPATIBILITY.md](COMPATIBILITY.md). This document is the architecture.

---

## 1. Core mechanics

### The unit of safety is ownership, not locking

The world is partitioned by position. A **region** owns a set of chunks and everything in them, and
exactly one thread may touch that state at a time — the thread currently ticking it. Threads do not
share one world and coordinate through locks; the world is split and each part has one owner.

The credential is the thread's own type. A thread either **is** a `TickThread` holding a claim
covering what it touches, or it may not touch it. There is no flag to set, nothing to declare, and
therefore nothing to forget:

```java
public static boolean isTickThread()      // Thread.currentThread() instanceof TickThread
public static RegionContext currentContext()
```

Claims nest **by containment only** — global ⊃ level-wide ⊃ sectioned. `TickThread.enterRegion`
rejects a claim the current one does not contain, because that would mean holding two disjoint
exclusive claims at once, which is the exact state the model exists to make impossible. Narrowing is
always legal; widening never is. That asymmetry is load-bearing and shows up again in §3.

### Geometry

`RegionSections.SHIFT = 3`, so a section is 8×8 chunks (128 blocks). `MERGE_RADIUS = 1`: regions
within one section of each other merge. **Areas must be more than 256 blocks apart to stay distinct
regions** — every stress test depends on this, and getting it wrong silently produces one region and
no parallelism.

`ThreadedRegionizer` maintains the partition from `ChunkEvent.Load`/`Unload`. It also has a backstop
that matters more than the events do: `adopt(chunkX, chunkZ)` brings unknown ground into the
partition on demand and **never returns null**. Entity attribution goes through it, which is why
`unownedTicks()` reads zero even when a chunk system loads ground the events never announced.

### How a tick runs

`MinecraftServer.tickChildren` iterates levels in a plain sequential loop, narrowing the claim to
each level in turn. **While one level ticks, no thread is inside any other.** That property is
relied on in §3 and is the first thing to re-check if levels ever tick concurrently.

Within a level, `RegionTickLoop` buckets entities and block-entity tickers by owning region, then:

```java
if (RegionTickScheduler.isEnabled() && countNonEmpty() > 1) runParallel(...);
else                                                        /* sequentially, region by region */
```

**Parallel dispatch requires at least two regions holding ticking entities in the same tick.** A
single player produces one region, so a single player produces no parallelism at all — measured
three times, `0 barrier(s) over 0 region task(s)` every session. This is the single most
misunderstood property of the engine: most "the parallel engine broke X" reports are about code that
never ran a worker.

Block-entity tickers are bucketed but ticked **sequentially**; only entities are dispatched.

### The barrier

Regions tick in parallel *within* a tick; the tick does not advance until every region task has
finished. Level-wide phases then run with no region in flight. Independent region clocks (Folia's
stage 2) are deliberately **not** implemented — under a barrier an ownership mistake is confined to
one tick with every participant still on the stack, which is what makes this stage analysable.

Workers are `TickThread`s created by `RegionTickScheduler`, marked `isWorker()` so telemetry can tell
them from the server thread — both hold claims, so the claim alone cannot distinguish them.

A region task that throws **fails the barrier**. Never swallow it: a race that surfaces as an
exception has usually already left something inconsistent, and continuing turns a diagnosable crash
into corruption somewhere unrelated.

### State taxonomy — the mechanism follows from what the state *is*

| Nature | Mechanism | Members |
|---|---|---|
| tick-local (empty between calls) | per-thread `RegionizedData` | neighbour updater, block-snapshot capture, pending BE tickers |
| region-lifetime, position-keyed | `RegionizedState` + migration | block events, entity section index |
| — of those, caches | migration = discard | `PathTypeCache` |
| — of those, placeless | migration = deliberate no-op | per-region RNG, sub-tick counter |
| identity-keyed (by id/uuid) | stays shared, made lock-free | `EntityLookup`, `ChunkMap.entityMap`, `EntityTickList`, `knownUuids`, `navigatingMobs`, `dragonParts` |
| persistent (`SavedData`) | stays shared, one bounded lock | `RandomSequences` |

Why identity-keyed state is not partitioned: ownership can split anything keyed by *position*,
because a region is an area. `getEntity(id)` must answer for the whole level from any thread — a
region-bounded answer would be wrong, not narrower. Deferring the writes fails too, because
`addNewEntity` decides accept-or-reject from the index and the caller acts immediately.

---

## 2. Data safety

### The inbox protocol — cross-region and cross-level work

Inside one tick a region owns its ground and nothing else. Reaching into another region
synchronously is the one operation the model forbids, because it cannot be made safe by ordering.

- **Same level, another region:** `Region.inbox().post(runnable)` runs it on that region's thread at
  the start of its next tick. Mail is drained in `enterLevelRegion`, immediately after ownership is
  taken and before the region does any of its own work, so a message observes the region either
  fully before or fully after its tick, never midway.
- **Another level:** `EntityTransfer`. Vanilla's `changeDimension` removes from one level and
  inserts into another in one stack frame, which mutates two regions from one thread. It is split:

  1. **Source region, now.** A destination-typed copy is built, given the original's state, and the
     original is removed. Both touch only the source and the new object.
  2. **Destination region, on its own tick.** The arrival portal is located or created and the copy
     inserted. Both are destination work done by the destination's owner.

  **The original is removed before the copy is placed, never the reverse.** A window where it exists
  in both levels is an item and mob duplication bug — the exact failure a deferred-removal design
  produced in the predecessor PoC.

**Measured under load (2026-07-30):** `416 begun (416 on a region worker), 416 completed`. Every
transfer initiated by a worker, every one arrived, none lost. Begun and completed agreeing is the
property that matters; a transfer that posts but never materialises loses the entity silently.

Deliberately refused, falling back to vanilla's synchronous path:

- **Vehicles and passengers.** They move as a unit and vanilla recurses through them; splitting that
  across regions needs the whole stack to transfer atomically, which the protocol does not express.
- **Players.** `EntityType.PLAYER` is built with `createNothing`, so `create()` returns null and
  `beginPortalTransfer` refuses at the `copy == null` guard. This is load-bearing rather than
  incidental: the protocol replaces the original with a fresh instance of its type, and a fresh
  `ServerPlayer` has no connection. Anything that ever makes `EntityType.PLAYER` instantiable must
  add an explicit refusal first.

### The two deadlocks, and why the fixes are shaped the way they are

Both were found within a day of each other and both are the same mistake in different clothes: a
thread blocking on work it was itself refusing to do.

**1. The chunk executor's task guard.** `MainThreadExecutor.pollTask()` refuses the queue while a
narrowed claim is held, so level-wide block mutations cannot run under a claim that does not cover
them. Right for a caller draining the queue *opportunistically* inside a region tick — the work
loses nothing by happening a few phases later. Fatal for `managedBlock`, which drains because it
**cannot proceed** until a future completes, and that future completes by running a task in that
same queue:

```
tickBlockEntities → VaultBlockEntity.setChanged → updateNeighbourForOutputSignal
  → getBlockState → getChunk → managedBlock → pollTask → refused → park → watchdog at 60s
```

Zero mods, fresh world, one minute after a player joined. The distinction is not *who* is asking but
**whether the asker is blocked on the answer**: `ServerEngine.enterChunkWait()` scopes the blocking
case, `mayRunGlobalTasks()` permits it and counts it, and an opportunistic drain is still refused.

It never appeared under the modpack because C2ME loads chunks on its own threads, so the future
completed without the main thread's queue being involved. **The engine had been depending on a
third-party chunk system to avoid deadlocking, and nobody knew.**

**2. The region barrier.** A worker reading a chunk its region does not own cannot answer it itself —
the chunk system belongs to the server thread — so vanilla hands the request over and blocks:

```
serverengine-region-15   getChunk → supplyAsync(mainThreadProcessor).join()   waiting for the server thread
Server thread            runAndAwait → invokeAll                              waiting for the worker
```

Reproduced instantly by Create: Aeronautics, whose Sable sub-levels put entities on ground no region
owns, so every nearby entity tick walks into the foreign-read fallback. **The barrier now waits by
working**: it submits the batch and services the chunk queue while it is in flight, parking only when
there is nothing to run. It is the only queue it may touch there — it still holds the level-wide
claim, and the work it runs is precisely what a worker is blocked on.

**Measured under load: `6139 chunk task(s) run by the barrier for blocked workers`.** Each one would
have been a hang. The clean room had recorded five such hand-offs across a whole run and got away
with all five, which is why this survived so long.

---

## 3. Bounded exceptions — stated out loud, counted, never hidden

Three places knowingly exceed the model. Each is counted, each appears in the shutdown summary, and
each is written down here so it is a decision rather than a leak.

| Exception | Why it cannot be removed | Guarded by |
|---|---|---|
| **Player dimension change** | a player cannot be copied, so the transfer stays vanilla's synchronous cross-level call | benign only because levels tick sequentially; **reported as a violation if driven from a worker** |
| **Blocking chunk wait** | the alternative is the deadlock above | scoped, counted; opportunistic drains still refused |
| **`RandomSequences`** | persisted, so partitioning would let a region split re-roll loot | one lock on the sequence's own generator, off the tick path |

`ChunkMap.TrackedEntity.seenBy` is a fourth, weaker case: a plain identity `HashSet` that is safe
only because the barrier keeps level-wide phases exclusive of region ticks. It is not in the table
because nothing enforces it — if the barrier ever weakens, this is the first thing that breaks.

---

## 4. Instrumentation — the shutdown summary is the product

Every number below exists because a null result was once misread. Read them together; individually
several of them lie.

- `N barrier(s) over M region task(s)` — **read this first.** Zero means no worker ran and nothing
  about parallelism was tested, whatever else the run says.
- `owned (direct)` / `foreign (blocking hand-off)` chunk reads — foreign reads are the deadlock path;
  they must be few and they must fall back.
- `chunk task(s) run by the barrier for blocked workers` — non-zero means the barrier had to work.
- `entity transfers: X begun (Y on a region worker), Z completed` — **X must equal Z.**
- `entity tick(s) on unowned ground` — must stay at zero; `adopt` guarantees it.
- `placeless ticker tick(s)` — separate on purpose. Lithium parks idle block entities behind a
  placeholder with no position; those cannot belong to a region and are not a defect. One counter for
  both once cost a full session's wrong conclusions.
- `N ownership violation(s) across M check(s)` — **zero violations across zero checks is not a pass.**

Policies: `-Dneoforge.serverengine.ownership=OFF|LOG|STRICT` (default `LOG`), parallelism off unless
`-Dneoforge.serverengine.parallel=true`. Operator switches in `server.properties`:
`region-debug-logging`, `simple-console`.

### The reference measurement (2026-07-30, 4 mods, 4 forceloaded regions, 7m41s)

```
7918 barrier(s) over 31594 region task(s)      (3.99 regions per barrier)
62 908 220 owned chunk reads, 400 foreign at 1 call site
6139 chunk tasks run by the barrier for blocked workers
416 transfers begun (416 on a worker), 416 completed
0 ownership violations across 2 128 429 checks
0 entity ticks on unowned ground
```

The one remaining foreign-read call site is `ServerChunkCache#getChunkNow:206`. It falls back
correctly; closing it is not urgent but it is the last one.

---

## 5. Known issues and todos

**Needs a real client — cannot be driven headless:**

- **Piston flying machines across a region border.** The highest-value untested case: this run
  exercised *entity* ownership across borders thoroughly and *block* ownership across borders not at
  all. A machine that continuously crosses a section boundary is the direct test.
- **Player dimension change under load.** Measured once, benign, but only ever one at a time.
- **The player surface generally**: netty threads, `PlayerList`, `seenBy`. Vanilla confines packet
  handling to the server thread (42 of 51 handlers call `ensureRunningOnSameThread`, and the nine
  that do not either defer internally or touch no world state), so the exposure is modded payloads
  registered with `executesOn(NETWORK)` or through raw `NetworkRegistry.register`. The server names
  those at boot. In the 212-mod pack that was five payloads, all from Placebo.
- **PvP and two players at one border.**

**Engine work:**

- `ServerChunkCache#getChunkNow` — the last foreign read.
- Sable's physics sub-levels are ground no region owns, so every entity near a contraption takes the
  foreign-read path. Correct now, but serial. Registering sub-levels as their own regions would be
  the real fix.
- Rider stacks in `EntityTransfer`.
- Independent region clocks (stage 2). **Re-read §3 before starting**: two of the three bounded
  exceptions are only safe because levels tick sequentially.

---

## 6. Phase 2 — the optimizer problem

The most consequential finding of the whole session, and it is not a bug in any one mod.

**Chunk-system and tick optimizers rewrite exactly the code this engine patches.** Three measured
cases:

| Mod | What it did | How it presented |
|---|---|---|
| **Lithium** | `@Overwrite` on `ServerChunkCache.getChunk` | ownership fast path silently deleted — **0 owned reads where the clean room produced a billion**; no crash, no warning |
| **C2ME** | `shortcutGetChunk` injected at the head of the same method; own chunk-loading threads | same silence again *after* the Lithium fix; and it masked deadlock #2 for weeks, and it broke `/forceload` so no headless test could ever populate a second region |
| **C2ME** | thread assertions (`preventAsyncEntityUnload`) | hard crash 28s after boot |

Note what these have in common: **two of the three were silent.** An optimizer does not usually
announce that it has replaced your code — it just makes your instrumentation read zero. That is
worse than a crash, and it is why this is a boot-time concern rather than a documentation one.

None of them are *incompatible* in the sense of unusable — the modpack ran for hours with both, and
the compat shims in the companion mod handle C2ME's two assertions. But every one of them cost days
to find, and each was found only because a counter that should have been large was zero.

### The requirement for Phase 2 — and one objection

The brief was: detect known optimizers at boot and rename them to `.jar.disabled` automatically.

**Detect and refuse, yes. Rename the user's files, no** — and I would push back on that specifically
before anyone implements it:

- Renaming a file the operator installed is a change to their machine made by a server process, with
  no prompt and no record they will find when the mod "disappears". The next person debugging it
  looks in `mods/`, sees nothing, and has no reason to suspect the server ate it.
- Detection is a name-and-version heuristic. When it is wrong it silently disables something the
  operator needs, and the failure mode is a mod that stops existing rather than an error.
- It is not reversible by the person most likely to hit it.

The safer shape, same protection:

1. **Scan the loading mod list at boot** for known chunk-system and tick optimizers by mod id
   (`lithium`, `c2me`, `krypton`, `radium`, `canary`, …).
2. **Refuse to start**, with a message naming each mod, what it replaces, and the exact line to
   remove or the config switch that neutralises it — Lithium's `mixin.world.chunk_access=false` is
   the precedent.
3. **An explicit override** (`-Dneoforge.serverengine.allowOptimizers=true`) for someone who has read
   the message and knows what they are doing, because Lithium *was* made to work that way.
4. **A boot-time report of what actually got overwritten**, which is the part that would have saved
   the most time here: after mixin application, check that the engine's own call sites are still
   present in the classes that carry them. `javap`-equivalent verification at runtime turns "the
   counter is zero" into "Lithium removed our fast path" at the moment it happens.

Point 4 is worth more than points 1–3 combined. Blacklists go stale; a check that the patch is still
in the bytecode does not.
