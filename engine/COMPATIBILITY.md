# Writing mods for the regionised server engine

This is a fork of NeoForge 1.21.1 whose server ticks the world in **regions**: the world is
partitioned by position, each region is owned by exactly one thread at a time, and a thread may only
touch state the region it holds covers. Everything else about NeoForge is unchanged.

The good news first, because it is most of the story: **the overwhelming majority of mods need no
changes at all.** Of 212 mods in the reference modpack, three needed anything, and two of those were
performance mods rewriting the chunk system. This document exists so that if yours is the fourth,
you can tell quickly and know what to do.

---

## What the engine does not change

Worth stating plainly, because these come up as guesses whenever something looks odd:

- **Spawning.** `NaturalSpawner`, mob caps, spawn weights and per-category counting are untouched.
  There is no engine code anywhere near them.
- **Registries.** Nothing is added, removed or reordered.
- **Events.** Every NeoForge event fires where it always did, on the thread that always fired it.
- **World format.** A world from vanilla NeoForge loads here and vice versa.
- **Ticking order between levels.** `MinecraftServer.tickChildren` still iterates levels
  sequentially. While one level ticks, no thread is inside another.

If you are debugging something and the engine is a suspect, check the shutdown summary first — it
reports how much parallel work actually happened. `0 barrier(s) over 0 region task(s)` means no
region worker ran at all that session, and an engine that ran nothing in parallel cannot be the
cause of a concurrency symptom.

---

## Rule 1 — the thread is the credential

A thread may touch world state if and only if it **is** a `TickThread` **and** holds a claim
covering what it is touching. There is no flag to set and no way to declare yourself safe.

```java
// net.neoforged.neoforge.serverengine
ServerEngine.isOwned();                    // does this thread hold any claim?
ServerEngine.claimsChunk(level, cx, cz);   // does it cover this chunk?
```

Claims nest by containment only: **global ⊃ level-wide ⊃ sectioned**. The server thread holds the
global claim outside level ticks, narrows to a level while that level ticks, and narrows again to a
region while that region's entities and block entities tick. Region workers hold sectioned claims.

**What this means for you:** if your code runs from a tick — an entity tick, a block entity tick, a
block update — you are already inside the right claim and nothing changes. If your code runs from a
thread *you* created, a thread pool, a netty handler, or a `CompletableFuture` callback, you may not
touch the world from it. That was already true in vanilla; here it is checked.

### How to route work back onto a legal thread

Use what you already use:

```java
server.execute(() -> { /* runs on the server thread, under a claim */ });
```

`MinecraftServer.execute()` keeps its contract exactly: the task is enqueued to the global tick and
runs where world access is legal.

---

## Rule 2 — network payloads

**If you register payloads the normal way, you are already correct and can skip this section.**
`PayloadRegistrar` defaults to `HandlerThread.MAIN` and wraps your handler in
`MainThreadPayloadHandler`, which is `context.enqueueWork(...)` under another name. You do not need
to call `enqueueWork` yourself; NeoForge inserts it.

Two ways to end up on the network thread anyway:

```java
registrar.executesOn(HandlerThread.NETWORK)   // deliberate opt-out
NetworkRegistry.register(...)                  // the raw entry point, which does not wrap
```

Both are legitimate — for handlers that do no world access. Neither is safe if you then touch a
level, an entity or a block entity, because a netty thread is not a `TickThread`, holds no claim,
and cannot acquire one.

The server **names these at startup**, once per payload, so you never have to guess:

```
Payload yourmod:something is registered for network-thread execution; its handler holds no region claim
```

If your payload appears there and its handler touches the world, wrap that part in
`context.enqueueWork(...)`. The engine does not force this on you — overriding a handler that asked
for the network thread would break the case it asked for.

---

## Rule 3 — crossing regions and levels

Inside one tick, a region's thread owns its own ground and nothing else. Reaching into another
region synchronously is the one thing the model forbids, because that is the operation that cannot
be made safe by ordering.

- **Same level, another region:** post a message. `Region.inbox().post(runnable)` runs it on that
  region's own thread, at the start of its next tick.
- **Another level:** entities are moved by `EntityTransfer` — removed by the region that owns them,
  materialised by the region that owns the destination, one tick later. This is why a dimension
  change is no longer instantaneous. It is the same property Folia has.
- **Players are the exception.** `EntityType.PLAYER` cannot be instantiated and a fresh
  `ServerPlayer` would have no connection, so a player's dimension change stays vanilla's single
  synchronous call across two levels. It is scoped, counted and reported in the summary. It is safe
  today only because levels tick sequentially — see *Known gaps*.

If your mod teleports entities across dimensions, you get the transfer protocol for free; you do not
call it. If your mod teleports *players*, you are on the same synchronous path vanilla is.

---

## Rule 4 — level-wide state that stays shared

Some state cannot be partitioned by position, because it must answer for the whole level from any
thread. `getEntity(id)` cannot return a region-bounded answer — that would be wrong, not narrower.
Those structures stay shared and were made lock-free instead:

| Structure | What it is |
|---|---|
| `EntityLookup.byId` / `byUuid` | identity indices |
| `ChunkMap.entityMap` | tracked entities by id |
| `EntityTickList` | the tick list |
| `PersistentEntitySectionManager.knownUuids` | duplicate-uuid check |
| `ServerLevel.navigatingMobs`, `dragonParts` | level-wide sets |

**`ChunkMap.TrackedEntity.seenBy` is deliberately not in that table.** It is still a plain identity
`HashSet`, and it is safe only because the barrier keeps level-wide phases exclusive of region
ticks. If you iterate or mutate it from a thread of your own, you will corrupt it. Broadcast through
the level (`ServerLevel.broadcastEntityEvent`, `ChunkMap.broadcastAndSend`) rather than reaching
into the set.

The same caution applies to `PlayerList.players`, `playersByUUID` and `ServerLevel.players`: plain
collections, written only during level-wide phases. Read them from a tick, never from your own
thread.

---

## Mixins

The engine patches vanilla methods. Two failure modes are worth knowing, both measured:

**1. `@Overwrite` on a method carrying an engine call site deletes it.**
Lithium's `world.chunk_access.ServerChunkCacheMixin` `@Overwrite`s `ServerChunkCache.getChunk`,
which is where the region-ownership fast path lives. The result was not a crash — it was silence:
zero owned chunk reads where the clean room produced a billion. If you overwrite a method, you own
everything that was in it.

**2. Injecting at the head of another mixin's handler runs before that handler's own checks.**
Worth remembering generally, and the reason the engine's own C2ME shims repeat the thread test they
are widening.

If you need to change engine behaviour, the engine's own compat shims live in a companion mod and
use MixinSquared's `@TargetHandler`. That is the supported shape: widen an assertion, do not delete
it.

---

## Testing your mod against the engine

Three ownership policies, set with a system property:

```
-Dneoforge.serverengine.ownership=OFF      # checks skipped
-Dneoforge.serverengine.ownership=LOG      # default: report once per call site, keep running
-Dneoforge.serverengine.ownership=STRICT   # throw on the first violation
```

**Develop against `LOG`, not `STRICT`.** `LOG` inventories *every* violating path in one run;
`STRICT` reveals exactly one per boot and then stops. Run your mod, exercise it, then read the
summary at shutdown:

```
[ServerEngine] N ownership violation(s) across M check(s), at K distinct call site(s):
[ServerEngine]   your.mod.Class#method:123
```

Each line is a place your code touched world state from a thread that did not own it. `0 violations
across 0 checks` is not a pass — it means the detector never ran; check that the run actually
exercised your code.

Parallelism is off unless enabled, and needs at least two populated regions before any worker runs:

```
-Dneoforge.serverengine.parallel=true
```

Two operator switches in `server.properties`, both defaulting to `false`:

- `region-debug-logging` — reports regions ticking more than 500 entities on one thread, broken down
  into monsters, passive mobs, items and other. A region is one thread, so its entity count is its
  serial cost.
- `simple-console` — suppresses the engine's recurring progress chatter. Never suppresses warnings,
  violations or the shutdown summary.

---

## Known gaps

Stated rather than hidden, because a mod author debugging one of these deserves to know it is ours:

- **Player dimension change** performs a synchronous cross-level mutation. Benign while levels tick
  sequentially; it is reported if it is ever driven from a region worker.
- **`seenBy`** is protected by the barrier rather than by its own type, as above.
- **Vehicles and passengers** fall back to vanilla's synchronous dimension change; the transfer
  protocol does not yet move a rider stack atomically.
- **Independent region clocks** (Folia's stage 2) are not implemented. Regions tick in parallel
  *within* a tick and the tick does not advance until all are done.

---

## Reference launcher

The GUI's **Reboot** button asks for exit code 66 and expects the launch script to act on it. The
installer's generated `run.bat` does not, so replace it with:

```bat
@echo off
:start
java @user_jvm_args.txt @libraries/net/neoforged/neoforge/<version>/win_args.txt %*
if "%ERRORLEVEL%"=="66" (
    echo [launcher] Reboot requested - starting again...
    goto start
)
echo [launcher] Server exited with code %ERRORLEVEL%.
pause
```

Only code 66 restarts. Any other exit stops at the `pause`, so a crash stays on screen instead of
restarting into the same crash.
