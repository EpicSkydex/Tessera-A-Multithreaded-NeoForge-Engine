"""The split-migration corridor, driven over RCON.

Same geometry as SplitMigrationCorridorTest in the fork; if the two ever disagree the test is
right and this is wrong. Sections are 8 chunks, so section S covers blocks 128*S .. 128*S+127
and its local chunk (4, 4) — the only chunk whose 5x5 forceload halo stays inside the section —
is at block 128*S + 64.

    X:  491 492 493 494 495 | 496  497  498 | 499 500 501 502
        +-------------------+  B1   B2   B3  +---------------+
  502   | A   A   A   A   A |                | H   H   H   H |
  500   | A   A   A   A   A |--o----o----o---| H   H   H   H |   player parks in (500, 500)
  498   | A   A   A   A   A |                +---------------+

Usage:
    python corridor.py build      forceload the anchor and the two outer bridge sections
    python corridor.py read       one reading of every partition counter
    python corridor.py close      forceload the middle bridge section  -> merge
    python corridor.py open       release it                           -> split
    python corridor.py cycle      close, read, open, read, with deltas
    python corridor.py where      the parking coordinates for the player
"""

import re
import sys
import time

from rcon import Rcon

SHIFT = 3
SECTION_CHUNKS = 1 << SHIFT

ANCHOR_X = range(491, 496)
ANCHOR_Z = range(498, 503)

BRIDGE_WEST = 496
BRIDGE_MIDDLE = 497
BRIDGE_EAST = 498
BRIDGE_Z = 500

PLAYER_SECTION_X = 500
PLAYER_SECTION_Z = 500

VIEW_DISTANCE = 10
PLAYER_HALO = VIEW_DISTANCE + 2
FORCELOAD_HALO = 2


def centre_block(section):
    """Block coordinate of the section's local chunk (4, 4)."""
    return (section << SHIFT << 4) + 64


def centre_chunk(section):
    return (section << SHIFT) + 4


def corridor_sections():
    for x in ANCHOR_X:
        for z in ANCHOR_Z:
            yield x, z
    yield BRIDGE_WEST, BRIDGE_Z
    yield BRIDGE_EAST, BRIDGE_Z


# --- counters ---------------------------------------------------------------------------


def read_counters(rcon, dimension="minecraft:overworld"):
    """Parses /tessera partition into a flat dict for one dimension."""
    text = rcon.command("tessera partition")
    text = re.sub(r"§.", "", text)

    wanted = None
    counters = {}
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("minecraft:") or re.match(r"^[a-z0-9_]+:[a-z0-9_/]+$", stripped):
            wanted = stripped == dimension
            continue
        if wanted:
            for key, value in re.findall(r"(\w+)=(-?\d+)", stripped):
                counters[key] = int(value)
    counters["_raw"] = text
    return counters


COUNTER_ORDER = [
    "regions", "sections", "largest", "liveChunks",
    "sectionsAdded", "sectionsRemoved", "chunkReleases", "adopted",
    "merges", "splits", "splitsDeferred", "defects",
    "comparisons", "outside", "transitions", "merged", "splitMoves",
    "retired", "orphaned", "seeded",
]


def show(counters, label=""):
    if label:
        print(f"--- {label}")
    for key in COUNTER_ORDER:
        if key in counters:
            print(f"    {key:16s} {counters[key]}")


def delta(before, after, label):
    print(f"--- {label} (delta)")
    for key in COUNTER_ORDER:
        if key in before and key in after and after[key] != before[key]:
            print(f"    {key:16s} {before[key]:>8} -> {after[key]:<8} ({after[key] - before[key]:+d})")


def settle(rcon, rounds=40, quiet_rounds=4, delay=3.0):
    """Waits until liveChunks stops moving, so a reading is never taken mid-generation."""
    previous = None
    quiet = 0
    for _ in range(rounds):
        counters = read_counters(rcon)
        live = counters.get("liveChunks")
        if live == previous:
            quiet += 1
            if quiet >= quiet_rounds:
                return counters
        else:
            quiet = 0
            print(f"    liveChunks {previous} -> {live}", flush=True)
        previous = live
        time.sleep(delay)
    print("    [!] never settled", flush=True)
    return read_counters(rcon)


# --- actions ----------------------------------------------------------------------------


def do_build(rcon):
    print(rcon.command("forceload query").strip())
    added = 0
    for x, z in corridor_sections():
        reply = rcon.command(f"forceload add {centre_block(x)} {centre_block(z)}")
        if "Added" not in reply and "hinzu" not in reply.lower():
            print(f"  [!] section ({x}, {z}): {reply.strip()}")
        added += 1
    print(f"  {added} sections force-loaded, one centred chunk each")
    print("  waiting for generation to settle")
    show(settle(rcon), "after build")


def do_close(rcon):
    print(rcon.command(f"forceload add {centre_block(BRIDGE_MIDDLE)} {centre_block(BRIDGE_Z)}").strip())


def do_open(rcon):
    print(rcon.command(f"forceload remove {centre_block(BRIDGE_MIDDLE)} {centre_block(BRIDGE_Z)}").strip())


def do_cycle(rcon):
    before = settle(rcon)
    show(before, "before the cycle")

    do_close(rcon)
    merged = settle(rcon)
    delta(before, merged, "close the gap: expect merges +1, merged +9, liveChunks +25")

    do_open(rcon)
    split = settle(rcon)
    delta(merged, split, "open it: expect splits +1, splitMoves +9, retired +1, liveChunks -25")

    print("\n=== verdict ===")
    print(f"  merged      {merged['merged'] - before['merged']:+d}   (predicted +9)")
    print(f"  splitMoves  {split['splitMoves'] - merged['splitMoves']:+d}   (predicted +9)")
    print(f"  retired     {split['retired'] - merged['retired']:+d}   (predicted +1, the released section only)")
    print(f"  defects     {split.get('defects')}")


def do_where(_rcon):
    px, pz = centre_chunk(PLAYER_SECTION_X), centre_chunk(PLAYER_SECTION_Z)
    print(f"  park on block  x={px * 16 + 8}  z={pz * 16 + 8}   (chunk {px}, {pz}, section "
          f"{PLAYER_SECTION_X}/{PLAYER_SECTION_Z})")
    print(f"  /tp <name> {px * 16 + 8} ~ {pz * 16 + 8}")
    middle_max_chunk = ((BRIDGE_MIDDLE + 1) << SHIFT) - 1
    print(f"  do not walk west of chunk {middle_max_chunk + PLAYER_HALO + 1} "
          f"(block {(middle_max_chunk + PLAYER_HALO + 1) * 16}) or the halo holds the bridge open")


ACTIONS = {
    "build": do_build,
    "read": lambda rcon: show(read_counters(rcon), "now"),
    "close": do_close,
    "open": do_open,
    "cycle": do_cycle,
    "where": do_where,
    "settle": lambda rcon: show(settle(rcon), "settled"),
}

if __name__ == "__main__":
    action = sys.argv[1] if len(sys.argv) > 1 else "read"
    if action not in ACTIONS:
        print(__doc__)
        sys.exit(2)
    if action == "where":
        do_where(None)
        sys.exit(0)
    with Rcon() as connection:
        ACTIONS[action](connection)
