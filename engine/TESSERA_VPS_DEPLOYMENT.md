# Tessera — VPS deployment and the Phase 3 play-test

For the people actually playing on it. Section 3 is the part that matters: it is the only way we
can prove the tracker index, and it needs humans doing specific things, not just being online.

---

## 1. Deploy

```bash
# On the VPS, in the server directory
rm -rf libraries                      # a stale artifact will reproduce a bug that is already fixed
java -jar neoforge-<version>-server-engine-stage-0-installer.jar --installServer
```

`user_jvm_args.txt` — the whole Tessera configuration lives here:

```
-Xms4G
-Xmx6G
-Dneoforge.tessera.ownership=STRICT
-Dneoforge.tessera.parallel=true
-Dneoforge.tessera.trackerShadow=true
```

`start.sh`:

```bash
#!/usr/bin/env bash
cd "$(dirname "$0")"
exec java @user_jvm_args.txt @libraries/net/neoforged/neoforge/<version>/unix_args.txt --nogui
```

Note **`unix_args.txt`** on Linux — `win_args.txt` is the Windows one and will not work.

Run it under `screen` or `tmux`, not `nohup`: Tessera's console colours and the boot banner need a
terminal, and a redirected stdout deliberately turns them off.

### What the flags do

| Flag | Effect |
|---|---|
| `ownership=STRICT` | an ownership violation throws instead of being logged. **Keep this on.** The whole point of a play-test is to find one. |
| `parallel=true` | region workers. Defaults to cores − 1, so 5 on the 6-core VPS. |
| `trackerShadow=true` | runs the new watcher index beside vanilla and **stops the server if they disagree**. This is the feature under test. |
| `-Dneoforge.tessera.ansi=false` | add this only if the console shows escape codes instead of colour. |

**A crash with `Tracker shadow diverged from vanilla` is the test working, not the server breaking.**
Grab the whole block — it names the section, the chunk range, and which player is missing or
surplus — and send it over. That message is the entire deliverable of Phase 3.

### Sanity check before letting people in

```
/tessera info
```

Expect `Engine present: Yes`, `Ownership policy: STRICT`, `Parallel ticking: on`, and
`13 call site(s) intact`. If call sites are not intact, **stop** — a mod has overwritten engine code
and nothing measured afterwards means anything.

---

## 2. Server settings for the test

```properties
view-distance=10
simulation-distance=10
enable-command-block=true
max-tick-time=300000
```

`max-tick-time` is raised because chunk generation on a fresh world can exceed the default and kill
the server mid-test. Put it back to `60000` afterwards, or a real hang will go unnoticed.

---

## 3. What to do in-game

Region geometry, because every scenario below depends on it:

- A **section** is 8×8 chunks = **128×128 blocks**.
- Regions merge when they come within one section of each other, so **two areas closer than ~256
  blocks are a single region** and any test using them measures nothing.
- Loaded ground makes regions. Walking away unloads ground, which is what **splits** a region.

Check what the partition is actually doing at any point with:

```
/tessera regions
/tessera monitor
```

`/tessera monitor` is the live HUD — CPU, MSPT, heap, regions, barriers, worker load.

### Scenario A — make parallelism happen at all (do this first)

**Two players, at least 400 blocks apart**, both standing still with mobs or machines around them.

```
/tessera monitor
```

**Watch `Barriers`.** If it reads 0, no region worker has run and nothing else on the screen says
anything about parallelism. One player is one region and produces zero barriers — this has been
misread three times in this project's history, so it is the first number to look at, always.

Once barriers are climbing, everything else below is meaningful.

### Scenario B — the border crossing (the core tracker test)

Two players, ~400 blocks apart so you own separate regions. Then:

1. Walk **towards each other** slowly until your view distances overlap, then past each other.
2. Do it repeatedly, from different directions.
3. One of you sprint, the other walk — different rates of section crossing.

Each section boundary you cross is a watcher transition the index has to get exactly right. This is
the highest-value thing you can do and it costs nothing but walking.

### Scenario C — force a SPLIT (the migration nobody has proven)

This is the one the whole slice depends on. A split happens when loaded ground stops being
contiguous.

1. Both players stand in **one** connected area, so the partition shows `1 region(s)`.
2. Confirm with `/tessera regions`.
3. Now **walk apart, fast, in opposite directions** — at least 600 blocks each, without stopping.
   The middle unloads behind you and the region splits in two.
4. `/tessera regions` again: it should show `2 region(s)`.
5. Walk back together and watch it merge back to 1.

Repeat this five or six times. Every repetition exercises `split` and `merge` migration on real
watcher data.

**Variation worth doing once:** stop *exactly* at the moment the region splits — i.e. one of you
stands still while the other keeps walking. A player sitting on a region boundary while it changes
shape underneath them is the nastiest case there is.

### Scenario D — view-distance churn

While two players are near a border, one of you:

```
/tessera monitor
```

then change your client's render distance up and down a few times (Options → Video Settings). The
server recomputes the tracking view each time, which is a bulk watcher transition rather than the
one-section-at-a-time kind Scenario B produces.

### Scenario E — load, under all of the above

With scenarios B and C running, add work:

- A repeating command block doing `fill` on a slab of blocks (this drives the navigation routing
  that was fixed in the previous slice — block updates from a block entity run on a region worker,
  which console commands do not).
- A mob farm or a herd of animals in each player's area, so entities actually tick.
- Fly around in creative to load and unload ground quickly.

### Scenario F — dimension change

Both players, nether portals, back and forth a few times. Entity transfers between levels take the
inbox path; the counter must show begun == completed.

---

## 4. What to send back

Stop the server cleanly with `stop` — the summary only prints on a clean shutdown — and send the
last ~40 lines of the log. The lines that matter:

```
[Tessera] Tracker shadow minecraft:overworld: N section comparison(s) agreed, ...
          index: N transition(s), N merged, N split move(s), N retired, N orphaned
[Tessera] N barrier(s) over M region task(s)
[Tessera] No ownership violations across N check(s)
[Tessera] Navigations: ... N recompute(s) posted ... N applied on arrival
[Tessera] N inbox message(s) delivered across regions
```

**How to read it, honestly:**

| Line | What a bad answer looks like |
|---|---|
| `0 section comparison(s)` | the shadow measured **nothing**. Agreement means nothing here. |
| `0 merged` or `0 split move(s)` | a migration path never ran — Scenario C did not work, do it again |
| `0 barrier(s)` | no worker ever ran; you were never really in two regions |
| any `ownership violation` | send it immediately, that is the important one |
| `posted` ≫ `applied` | the navigation pre-filter is not doing its job |

The server prints its own warning if a migration path never ran. Believe it over any green-looking
number above it.

---

## 5. Known limits, so nobody reports them as bugs

- **The index is section-granular, vanilla is chunk-granular.** The shadow compares "does this
  player's view touch this section", which is exact at that granularity. It is not, and cannot be,
  a chunk-for-chunk comparison.
- **Sections outside the partition are skipped.** A player's view reaches past loaded ground; the
  index refuses to invent partition entries there. Counted, not compared.
- **Tracker shadow costs a comparison per tick.** Turn it off for a normal play session.
- **Piston flying machines across a region border** are still untested. If you build one, tell us —
  block ownership across borders is the last big untested surface.
- **Console colours need a real terminal.** Under a management panel that captures stdout, output is
  plain by design.
