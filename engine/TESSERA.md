# Tessera

A multithreaded Minecraft server engine, built as a NeoForge fork for 1.21.1. Author: EpicSkydex.

This document explains what Tessera is, what it guarantees, how it works, and — with equal weight —
what has been measured and what has not. The engineering handovers are
[HANDOVER_PHASE_3.md](HANDOVER_PHASE_3.md) (what changed most recently and what to do next),
[ARCHITECTURE_HANDOVER.md](ARCHITECTURE_HANDOVER.md) (the design), and
[COMPATIBILITY.md](COMPATIBILITY.md) (guidance for mod authors).

---

## 1. The problem

Vanilla Minecraft ticks one world on one thread. Every entity, every block entity, every scheduled
tick, every explosion, every chunk load — one thread, fifty milliseconds a tick. A server's capacity
is therefore capped by a single core, and has been since 2011. Modern hardware has not been the
constraint for a decade; the architecture has.

Every attempt to fix this runs into the same wall. World state is a large mutable graph with no
ownership discipline: an entity ticking here can read a block there, target a mob somewhere else,
and set off an explosion that modifies a hundred chunks. Simply running two ticks in parallel
corrupts the world in ways that surface minutes later and nowhere near the cause.

## 2. The approach: ownership, not locking

Tessera partitions each world into **regions** and gives each region to one thread at a time.

- The atom of ownership is a **section**: 8×8 chunks, 128×128 blocks.
- A **region** is a set of sections, and it is exactly a connected component: **any two sections
  within one section of each other belong to the same region.**
- A thread that holds a region's claim may touch that region's ground and nothing else.

That last invariant — the *merge radius* — is the whole safety argument. An entity near a section
edge reaches into its neighbours constantly. Guaranteeing that neighbours share an owner turns "do
not touch other regions" from a rule entities would violate continuously into one they satisfy
without knowing it exists.

The trade is deliberate and worth stating plainly: **regions grow to swallow whatever is connected.**
A long rail network, a sprawling factory, one player's loaded surroundings — all of it ends up on one
thread. A design that split them would be faster right up until it corrupted them.

### What happens at the edges

Work that genuinely crosses a region boundary is not performed across the boundary. It is **posted**
to the owning region's inbox and runs one tick later on that region's thread. Entity transfers,
spawns landing on foreign ground, and cross-region path recomputes all go this way. The cost is one
tick of latency; the alternative is either silent corruption or serialising the work that was
supposed to scale.

### Why not locks

A lock per chunk would be correct and unusably slow, and it would deadlock the first time a mod took
two of them in the wrong order. Ownership has no ordering problem because a thread holds exactly one
claim. The engine's only global lock is the one guarding the partition itself, taken at region tick
boundaries and never while running region logic or mod code.

## 3. The safety primitive

`Tessera.ensureOwned(level, position)` is placed where world state is entered and answers one
question: *is the calling thread the owner of the region covering what it is about to touch?*

It has three policies, chosen with `-Dneoforge.tessera.ownership=`:

| | |
|---|---|
| `OFF` | no checking |
| `LOG` | count and report violations, then proceed — the inventory mode |
| `STRICT` | throw on the first violation |

Every check is counted, passing or not. That pairing is not decoration: **zero violations out of zero
checks and zero violations out of millions look identical in a log, and only one of them is a
result.** Most of the defects found in this project were found because a counter existed to say a
mechanism had been *reached*, not merely that it was present.

## 4. Mod compatibility

This is a fork of NeoForge running real modpacks — 451 mods on All the Mods 10 — not a research
prototype. Two mechanisms protect that.

### The rule

> **Never change or remove a vanilla `INVOKE` instruction inside a method body.**

The compatibility surface is not the method signature; it is the calls inside the method. Mods attach
to instructions. Replacing a `Set` iteration with a `List` iteration removed two instructions that
Immersive Engineering had a mixin bolted to, and its wire-update callback died at class load, before a
single tick. Change the *collection* a loop iterates, keep its declared type and the calls in its body.

### The verifier

The companion mod reads the **post-mixin bytecode** of every class carrying an engine call site and
reports whether the call survived. It protects both Tessera's own calls and the vanilla instructions
other mods are known to inject on. Currently **24 protected call sites**. A restructuring that would
break somebody's modpack fails at boot instead.

### The optimizer guard

Lithium, C2ME, Krypton, VMP, ModernFix and friends reimplement the same subsystems Tessera owns. The
guard refuses to start when one is present, naming the mod, what it replaces and the exact line that
neutralises it — and marks each entry `MEASURED` or `PRECAUTIONARY`, because claiming a measurement
it does not have would cost the guard its credibility the first time it is wrong.

## 5. What runs in parallel today

- **Entity ticking**, bucketed by owning region and dispatched to a worker pool with a tick barrier.
- **Block-entity ticking**, per region.
- **Grouped per-chunk work** — scheduled ticks, block events.
- Level-wide phases (world border, weather, the chunk tick, saving) remain on the server thread.

The barrier also runs chunk tasks on behalf of workers blocked waiting for a chunk; without that, a
worker waiting for ground the server thread must load is a deadlock.

## 6. Observability

The engine is instrumented far past what a finished product would carry, on purpose. Every subsystem
reports a **pair** of numbers — an action and the thing that proves the action meant what its name
says. `posted` beside `applied`. `sectionsAdded` beside `sectionsRemoved`. `chunkAdmissions` beside
`chunkReleases`. `violations` beside `checks`, and `levelWideViolations` beside `levelWideChecks` —
a second pair rather than a larger first one, because one number covering both questions would be
just as true and would answer neither.

Read through the companion mod:

| | |
|---|---|
| `/tessera monitor` | live panel: CPU, MSPT, regions, barriers, chunk reads, violations, spawns |
| `/tessera partition` | every partition and watcher-index counter as `key=value` |
| `/tessera profile` | where a region tick's time goes, per phase, with median and p95 — and the barrier split into work, probing, waiting and a named residual, with `dispatchParallelism` beside `parallelism` |
| `/tessera regions` | the partition per level |
| `/tessera callsites` | every protected call site and its verdict |
| `/tessera info` | configuration, optimizer detection, verifier status |
| `/tessera policy` | change ownership enforcement at runtime |

### Shadow mode

`-Dneoforge.tessera.trackerShadow=true` runs the regionised entity-tracking index *beside* vanilla's
and **stops the server the moment they disagree**, naming the section and the player. A wrong answer
there is a player who silently stops being told about entities — it does not crash, it does not log,
and it surfaces a week later as a bug report. Shadow mode turns that into a crash at the tick that
caused it. It exists to be run deliberately, not in production.

## 6a. The defect that proved the rule, and what it cost to find

**Found 2026-08-06 by a third party, three players, one evening.** `PoiManager`'s village-distance
graph is level-wide, unsynchronised, and reachable from a region worker through ordinary mob AI —
`MoveThroughVillageGoal.canUse` → `isCloseToVillage` → `sectionsToVillage`. Two mobs in two regions
asking the same question at the same time corrupt it:

```
ArrayIndexOutOfBoundsException: Index -1 out of bounds for length 129
  at LongLinkedOpenHashSet.removeFirstLong ... at PoiManager$DistanceTracker.runAllUpdates
  ... at RegionTickLoop$Buckets.lambda$runParallel$0
```

It is a **fifth bounded exception** and it is in none of the three §3 of the architecture handover
names. Nothing guarded it and nothing counted it.

**Every ownership measurement in this document remains true and none of them covered this.**
`ensureOwned` sits on block writes; the POI graph is not a block write. `0 violations of 36 620 678
checks` answered the question it was pointed at, exactly as designed, and that question was not this
one. It is the clearest example this project has produced of its own central rule.

Until it is guarded: **`-Dneoforge.tessera.parallel=false`**. That switches the engine off, which is
the honest price of the alternative.

**The obvious check would not have caught it either.** `ensureOwned(level)` resolves through a
predicate documented as deliberately weak — it answers "is this claim about this level at all" — and
the worker in that crash held eight sections of the overworld. It would have passed.

### Measured before repaired

Build 21.1.320 counted the accesses instead of guessing at them. Two villages 3 200 blocks apart on
451 mods, villagers to query the POIs and zombies to walk to them, because `MoveThroughVillageGoal`
lives on `Zombie` and `Raider` and every synthetic load this project had ever run used cows:

```
Level-wide state: 5 545 454 accesses from region workers
                  in claim: 5 545 454      outside: 0
Ownership:        0 violations of 47 943 checks
```

**Ninety-five per cent of every POI check was a worker touching level-wide state** — not a rare race,
the steady state of any server with villagers. And **not one of five and a half million accesses named
ground the calling worker did not already own**, which is what the merge radius predicts: POI distance
reaches 96 blocks and a region owns everything within 128 of what it holds.

That number chose the repair. The contents are already partitioned; the workers collide on the
container. So the container became concurrent — `ConcurrentLong2ObjectMap`, keeping vanilla's declared
type because descriptors are what mixins match on — and the one structure a concurrent container
cannot fix, the distance graph's fixed-point propagation, took a lock. It is affordable for a reason
the measurement gives: the hot path does not take it.

The check that found the defect is now the check that proves the repair's premise still holds. An
access to the worker's own section is a bounded exception, counted; an access outside it is a
violation, because that is the moment a concurrent map stops being enough.

### Four more like it, and what is actually verified

`PoiManager` was one of five level-wide structures mob AI can reach. `StructureCheck` mutates two
caches **on its read path**, `Raids` keeps a plain `HashMap` read by four villager behaviours, and
`LevelTicks` carried a check that asks whether the thread holds *any* region — which every worker
does, so it could not fail. All three are repaired the same way: keep vanilla's declared types,
make the containers concurrent, and put a check on the one question the concurrency does not answer.

**Repaired is not the same as exercised, and the counters say which is which.** Every check now
records under its own structure name, and the first run with that breakdown reported five structures
by name — with `structure check cache` and `raid` simply absent, because nothing reached them:

| | repaired | exercised under load |
|---|---|---|
| `PoiManager`, four doors | yes | **yes** |
| `LevelTicks` | yes | **yes** |
| `StructureCheck` | yes | no — needs fresh chunk generation |
| `Raids` | yes | no — needs a player with Bad Omen |
| `GameEventDispatcher`, `EndDragonFight` | **no** | no |

**`-Dneoforge.tessera.parallel=false` remains the honest default.** Not because POI is broken — it is
not, and 5.5 million measured accesses say so — but because two repairs are untested against a real
load and two structures have not been touched at all.

---

## 7. What is proven, and what is not

Measurements, not intentions.

### Proven

| | |
|---|---|
| Ownership under parallel load | 6.19 billion owned chunk reads against 25 030 foreign, **0 violations in 1 616 902 checks** over two unattended 105-minute soaks — but see the warning below, which those checks were not pointed at |
| Ownership on 451 mods | 1 912 969 checks, 0 violations, 139 M owned reads against 222 foreign |
| Cross-region inbox delivery | 276 250 posted, 276 250 delivered |
| Partition membership | admission and release now key on the same predicate; 400 soak cycles return the partition to its exact starting shape every time |
| Entity-tracking index migration | 3 636 merges and 3 636 split moves over 404 unattended cycles, exactly 9 per split, predicted before the run |
| Tracker shadow, one player | 742 959 comparisons, 0 divergences |
| Tracker shadow, two players | 533 586 comparisons, 0 divergences — the first run where the comparison was a set on both sides |
| **Tracker shadow, two players, a whole session** | **966 508 comparisons, 0 divergences**, 701 transitions and 227 retirements, across chunk generation under movement and four real region splits with none deferred |
| What the barrier's time is made of | pump, probe, parked and a named residual, summing to the whole; 220 718 pumped tasks measured at 0.8 % of it |
| **Parallelism on 451 mods** | **`dispatchParallelism` 2.44** over fifty minutes of continuous chunk generation — 65 893 barriers, 97 % resolved without a park, on a spin budget the engine chose for itself |
| The barrier split earning its keep | that same run reads `parallelism` 1.84, a third lower, because **24.6 %** of barrier wall time was chunk work for blocked workers rather than waiting |
| Ownership across 451 mods, moving | 536 177 980 owned chunk reads, 3 misses; **1 violation of 36 620 678 checks**; 32 splits, 0 deferred, 0 partition defects |
| Modpack viability | ATM10 with 451 mods boots, runs, shuts down clean; 19 call sites, 0 deleted |

### Not proven

| | |
|---|---|
| **Tessera on Linux** | never run. The 92 % barrier gain is a Windows timer result; the platform most servers use is unmeasured in both directions |
| **Performance at the load this exists for** | many players, far apart, for hours — still not measured. It was **attempted** on 2026-08-06 by a third party with three players, and returned **no numbers at all**: the server crashed before a single reading was taken. What that run returned instead was §6a. The curve up to 2.36x is still the only thing measured |
| Why the curve falls above 609 us | `parallelism` peaks and then declines. Region imbalance is a suspect, not a finding |
| Long runs with real players | the longest measured session is 35 minutes, and only one of the two players was moving |
| Everything measured before 2026-08-06 | not wrong, but pessimistic by an unknown amount — all of it was taken through a 14.7 ms park |
| Piston machines across a region border | untested, needs a real client |
| **Level-wide state reachable from mob AI** | **`PoiManager` corrupts under two regions — §6a. Now counted at five call sites and still unrepaired; nothing has been measured through them yet, and there is no list of what else is like it** |
| Spawn-delivery ownership violations | 1–19 per run against millions of checks; attributed to the delivery path but not fully explained |

### Performance: the honest position

**The barrier spent thirty per cent of every tick asleep, and finding that changed the answer.**

A region is a serial unit, and one player's loaded surroundings are always exactly one connected
region. The ceiling is the number of *separated* activity centres, not the number of workers —
twenty-three threads cannot help a tick with one region in it.

### The sleep

While waiting for its workers the server thread called `LockSupport.parkNanos(50_000)`. That call
does not sleep for fifty microseconds; it sleeps until the host's scheduler returns, which at the
Windows default timer resolution is the 15.6 ms quantum. Measured against 641 us of region work:
**one park per barrier, 14 730 us each** — waking fourteen milliseconds after the work it was waiting
for had finished, on an empty world.

Three runs of identical load measured 1 704, 11 359 and 14 730 us, because that resolution is global
state other processes raise and drop. **Every performance figure this project published before
2026-08-06 was measured through it.**

The barrier now spins in short bursts that return to its own loop — still servicing the chunk queue,
because a spin that stops doing that deadlocks — and falls back to parking after a millisecond so a
heavy region does not burn a core. A/B on one server, one world, one load, with the load asserted
equal first:

| | no spin | spin |
|---|---|---|
| entity CPU | 3 132.8 ms | 2 955.8 ms |
| **barrier wall time** | **35 352.7 ms** | **2 772.6 ms** |
| parks | 2 402 | 81 |
| `parallelism` | 0.09 | 1.07 |

**A 92.2 % reduction for 1.2 % of one core.**

The budget is not a constant, and the first one was. A millisecond measured on the clean room caught
**1 barrier of 4 201** on ATM10, whose regions are three times heavier: the budget expired before the
work finished, so the barrier paid for spinning and then slept anyway. It now tracks the slowest
region task recently seen and clamps to [250 us, 10 ms] — the same code choosing 0.84 ms in the clean
room and 3.06 ms on 451 mods, resolving 100 % and 99 % of barriers without a park.

### What is left of the crossover

| entity CPU per region per tick | `parallelism` | |
|---|---|---|
| 296 us | **1.00** | break-even at the smallest load measurable |
| 324 us | 1.49 | |
| 302 us | 2.14 | |
| 609 us | **2.36** | against a ceiling of 3.0 with three regions |
| 1 279 us | 1.75 | |
| 2 600 us | 1.83 | |

**There is no crossover any more.** The earlier figure of about 5 ms was mostly that park; the
lowest rung this harness can produce now reads exactly 1.00, and everything above it gains. An
adaptive dispatcher that fell back to serial ticking under light load was designed and then retired
without being built, because there is no longer a load at which dispatching loses.

Three things the curve does not say. It does not isolate work per region — entity CPU is flat from
296 to 302 us while `parallelism` goes 1.00 to 2.14, so what grows there is the number of regions
*holding* entities. It is not monotonic, peaking at 2.36 and falling to 1.75, and there is no
explanation for that yet. And it is **largely a Windows result**: `parkNanos` granularity on Linux is
typically two orders of magnitude better, and nobody has ever run this engine there.

### What 0.61 turned out to mean

The two-player figure quoted here for weeks was ambiguous by construction: the barrier both waits
*and* runs chunk tasks for workers blocked on ground only the server thread can load, so its wall
time held work the ratio's numerator never saw. That total is now split into work, probing, waiting
and a named remainder.

Under a player moving through ungenerated ground — **220 718 pumped chunk tasks, 58 times the 3 831
that made the original figure unreadable** — the pumping is **0.8 %** of barrier wall time, at 1.8 us
per task. So 0.61 was genuine waiting. The count of pumped tasks was never a measure of their cost,
and the two readings that would have demanded opposite responses are one reading.

The gains this architecture is capable of require many players spread out, and **that case has still
not been measured.** What is now known is the shape of the curve leading to it.

## 8. Method

Three rules, earned rather than chosen. Every defect in this project that cost more than an hour
violated one of them.

1. **Decide the state's nature first** — level-wide, region-lifetime, position-keyed, tick-local. It
   picks the mechanism. The wrong answer here has been more expensive than any implementation error.
2. **Write the test before trusting a server run, and check it fails against the old behaviour.**
   Every slice that skipped this shipped a defect.
3. **A green run with a silent detector is worth nothing.** Pair every counter with the counter that
   would prove it means what its name says.

The recurring failure is worth naming, because it has appeared four times in different clothes: a
piece of state maintained from two places, where each place is individually correct and the two answer
slightly different questions. The inbox that was written to and never drained. The partition that
admitted ground on one predicate and released it on another. The tracker index whose seeding used a
different predicate from its oracle. The spawn router with five exits, four of them counted.

When state is maintained from two places, the question is not *is each one right*. It is *are they
the same predicate*.

## 9. Status

Stage 0 of a staged rollout: the ownership model is in place and enforced, instrumented everywhere,
with parallel region ticking switched on and the checks reporting rather than throwing. It boots and
runs a 451-mod modpack.

It reaches 2.36x on three regions and does not lose at any load that can be measured, after a
fourteen-millisecond sleep was found in every barrier and removed. What it is not yet is *tested at
the load this design was built for* — many players, far apart, for hours — or on Linux at all.
