"""Unattended soak for the split-migration corridor.

What this adds over the earlier soak: the bridge is in the programme. Every cycle closes and
reopens it, so `merged` and `splitMoves` run repeatedly rather than once, and they run while two
regions are actually ticking entities in parallel rather than on an idle server.

Each cycle:
    1. entities into both regions, so the barrier has two regions' worth of work to dispatch
    2. TNT in the anchor, well away from the player, for block events and explosion load
    3. close the bridge   -> merged +9      (the player's nine watched sections fold into the anchor)
    4. open it            -> splitMoves +9  (and retired +1: the released section, and only it)
    5. every invariant checked, and the partition asserted back to its exact starting shape
    6. everything spawned is killed, with a radius larger than an explosion throws items

Waiting is done on the counter that must move, not on a quiet period. A read taken too early then
costs a few seconds rather than being reported as a failed cycle - the earlier harness's settle loop
could not tell those apart.

Requires a player parked on the platform: watchers come from tracking views and nothing else can
produce them. Run `corridor.py where` for the spot.

    python soak.py [cycles]
"""

import re
import sys
import time

from rcon import Rcon
from corridor import (
    ANCHOR_X, ANCHOR_Z, BRIDGE_MIDDLE, BRIDGE_Z,
    PLAYER_SECTION_X, PLAYER_SECTION_Z,
    centre_block, centre_chunk, read_counters,
)

WATCHED_SECTIONS = 9

# Far enough from the player that nothing spawned here reaches them or their halo.
ANCHOR_CENTRE = (centre_block(ANCHOR_X[2]), centre_block(ANCHOR_Z[2]))
PLAYER_BLOCK = (centre_chunk(PLAYER_SECTION_X) * 16 + 8, centre_chunk(PLAYER_SECTION_Z) * 16 + 8)

MOBS_PER_REGION = 12
TNT_PER_CYCLE = 6
CLEANUP_RADIUS = 200

# What a run must never produce. Scraped from the log at the end, so a defect that logged and
# carried on is found even though nothing crashed.
DEFECT_PATTERNS = [
    ("tracker divergence", r"diverged from vanilla"),
    ("partition defect", r"Partition defect"),
    ("missed split", r"a split was missed"),
    ("disconnected region", r"is disconnected"),
    ("dropped mail", r"went empty with undelivered mail"),
    ("ownership violation", r"ownership violation\(s\)"),
    ("unowned tick", r"unowned tick"),
    ("call site missing", r"MISSING|call site\(s\) deleted|[1-9]\d* deleted"),
    ("engine exception", r"IllegalStateException|ConcurrentModificationException|NullPointerException"),
    ("watchdog", r"Can't keep up|watchdog|Server thread dump"),
]


class SoakFailure(Exception):
    pass


def wait_for(rcon, key, target, timeout=180.0, poll=2.0):
    """Blocks until a counter reaches {@code target}. {@return the counters at that moment}"""
    deadline = time.time() + timeout
    counters = read_counters(rcon)
    while counters.get(key, 0) < target:
        if time.time() > deadline:
            raise SoakFailure(f"{key} stopped at {counters.get(key)}, wanted {target}")
        time.sleep(poll)
        counters = read_counters(rcon)

    # One more read a beat later: the counter moving says the migration ran, not that everything
    # downstream of it has. The shape assertions below are only meaningful once it has.
    time.sleep(poll)
    return read_counters(rcon)


def spawn_load(rcon):
    ax, az = ANCHOR_CENTRE
    px, pz = PLAYER_BLOCK
    for _ in range(MOBS_PER_REGION):
        rcon.command(f"summon minecraft:pig {ax} 200 {az}")
        rcon.command(f"summon minecraft:pig {px} 245 {pz}")
    for index in range(TNT_PER_CYCLE):
        rcon.command(f"summon minecraft:tnt {ax + index * 3} 150 {az}")


def cleanup(rcon):
    ax, az = ANCHOR_CENTRE
    px, pz = PLAYER_BLOCK
    for x, y, z in ((ax, 128, az), (px, 128, pz)):
        for selector in ("@e[type=minecraft:pig]", "@e[type=minecraft:item]",
                         "@e[type=minecraft:tnt]", "@e[type=minecraft:falling_block]",
                         "@e[type=minecraft:experience_orb]"):
            rcon.command(f"execute positioned {x} {y} {z} run kill "
                         f"{selector[:-1]},distance=..{CLEANUP_RADIUS}]")


def check(counters, baseline, cycle):
    """Every invariant that must hold at the end of a cycle, with the partition back as it was."""
    problems = []

    if counters["defects"] != 0:
        problems.append(f"partition defects: {counters['defects']}")
    if counters["splitsDeferred"] != baseline["splitsDeferred"]:
        problems.append(f"splits deferred: {baseline['splitsDeferred']} -> {counters['splitsDeferred']}")
    if counters["orphaned"] != baseline["orphaned"]:
        problems.append(f"orphaned: {baseline['orphaned']} -> {counters['orphaned']}")
    if counters["adopted"] != baseline["adopted"]:
        problems.append(f"adopted grew: {baseline['adopted']} -> {counters['adopted']} "
                        "(the partition followed something onto ground it should not have)")

    # The shape assertion is the strong one. Counters can move for many reasons; the partition
    # returning to the exact section, region and chunk count it started with is the statement that
    # a merge and a split undid each other cleanly and left nothing behind.
    for key in ("sections", "regions", "liveChunks", "largest"):
        if counters[key] != baseline[key]:
            problems.append(f"{key}: {baseline[key]} -> {counters[key]} (expected the starting shape)")

    if problems:
        raise SoakFailure(f"cycle {cycle}: " + "; ".join(problems))


def log_position(path):
    """{@return the log's size before the run, so the scrape can start there}"""
    try:
        with open(path, "rb") as handle:
            handle.seek(0, 2)
            return handle.tell()
    except OSError:
        return 0


def scrape(path, offset=0):
    """Scrapes only what the run itself wrote.

    The first version read the whole file and reported 114 exceptions and a watchdog warning on a
    run that was completely clean - all of them from mod loading and the initial chunk load, minutes
    before the first cycle. A detector that fires on every boot is a detector people learn to ignore,
    which is the same argument the optimizer guard makes for marking entries MEASURED rather than
    claiming a measurement it does not have.
    """
    findings = []
    try:
        with open(path, "rb") as handle:
            handle.seek(offset)
            text = handle.read().decode("utf-8", "replace")
    except OSError as exc:
        return [("log unreadable", str(exc))]

    for name, pattern in DEFECT_PATTERNS:
        hits = re.findall(pattern, text)
        if hits:
            findings.append((name, f"{len(hits)} occurrence(s)"))
    return findings


def main(cycles, log_path=None):
    offset = log_position(log_path) if log_path else 0

    with Rcon() as rcon:
        players = rcon.command("list")
        if re.search(r"There are 0 of", players):
            print("[x] no player online — watchers come from tracking views and nothing else.")
            print("    merged and splitMoves cannot move. Park someone first: corridor.py where")
            return 1
        print(f"  {players.strip()}")

        start = read_counters(rcon)
        baseline = dict(start)
        print(f"  starting shape: regions={start['regions']} sections={start['sections']} "
              f"liveChunks={start['liveChunks']} largest={start['largest']}")
        print(f"  merged={start['merged']} splitMoves={start['splitMoves']} retired={start['retired']}\n")

        middle = (centre_block(BRIDGE_MIDDLE), centre_block(BRIDGE_Z))
        began = time.time()
        done = 0

        try:
            for cycle in range(1, cycles + 1):
                before = read_counters(rcon)
                spawn_load(rcon)

                rcon.command(f"forceload add {middle[0]} {middle[1]}")
                merged = wait_for(rcon, "merged", before["merged"] + WATCHED_SECTIONS)

                rcon.command(f"forceload remove {middle[0]} {middle[1]}")
                split = wait_for(rcon, "splitMoves", merged["splitMoves"] + WATCHED_SECTIONS)

                cleanup(rcon)
                time.sleep(2)
                after = read_counters(rcon)

                if after["retired"] != before["retired"] + 1:
                    raise SoakFailure(
                        f"cycle {cycle}: retired {before['retired']} -> {after['retired']}, wanted +1. "
                        "More than one section left the partition, so the cut was not surgical.")
                check(after, baseline, cycle)

                done = cycle
                elapsed = time.time() - began
                print(f"  cycle {cycle:3d}/{cycles}  merged={after['merged']} splitMoves={after['splitMoves']} "
                      f"retired={after['retired']}  shape ok  ({elapsed / 60:.1f} min)", flush=True)

        except SoakFailure as failure:
            print(f"\n[x] {failure}")
        except Exception as exc:  # noqa: BLE001 - a dead connection is the shadow stopping the server
            print(f"\n[x] lost the server after {done} cycle(s): {type(exc).__name__}: {exc}")
            print("    the tracker shadow stops the server on divergence — check the log first.")
        finally:
            print()

        try:
            end = read_counters(rcon)
            print("=== final ===")
            print(re.sub("§.", "", end["_raw"]))
            monitor = re.sub("§.", "", rcon.command("tessera monitor"))
            for line in monitor.splitlines():
                if re.search(r"iolation|nowned|arrier|laceless|egion tick", line):
                    print("  " + line.strip())
            print(f"\n  {done} cycle(s) in {(time.time() - began) / 60:.1f} min")
            print(f"  merged {start['merged']} -> {end['merged']}, "
                  f"splitMoves {start['splitMoves']} -> {end['splitMoves']}")
        except Exception as exc:  # noqa: BLE001
            print(f"  (no final reading: {exc})")

    if log_path:
        findings = scrape(log_path)
        print("\n=== log scrape ===")
        if not findings:
            print(f"  none of {len(DEFECT_PATTERNS)} defect patterns matched")
        for name, detail in findings:
            print(f"  [!] {name}: {detail}")

    return 0


if __name__ == "__main__":
    count = int(sys.argv[1]) if len(sys.argv) > 1 else 60
    path = sys.argv[2] if len(sys.argv) > 2 else None
    sys.exit(main(count, path))
