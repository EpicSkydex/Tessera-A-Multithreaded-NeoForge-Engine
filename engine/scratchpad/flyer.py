"""Builds a piston flying machine, and refuses to hand it over until it has seen it move.

Two things at once. It is an AFK load generator — a player stands on it and is carried through
ungenerated ground for as long as the run lasts, which is chunk generation under movement without
anybody at the keyboard. And it is the test for the one entry in TESSERA.md that has been marked
*"untested, needs a real client"* since the beginning: a piston machine crossing a region border.

Flying machines are finicky and this server has 451 mods on it. So the design is not asserted, it is
**raced**: several candidate layouts are built far apart, all of them are left alone for a while, and
the one that actually moved wins. A machine that quietly fails to fly looks exactly like one that
flies — on the profiler, on the partition panel, and in a log — which is the mistake this project has
made three times with mob loads and would make a fourth time here.

    python flyer.py build      lay out the candidates and report which one flew
    python flyer.py watch [n]  follow the winner for n seconds, reporting distance and regions
"""

import re
import sys
import time

from rcon import Rcon

# High above the terrain, in open air, so nothing collides with the machine and no terrain has to be
# cleared. Far from the measurement platforms so the two loads stay separable.
BASE_Y = 200
LANE_Z = 30_000
CANDIDATE_SPACING = 400

# Travelling east, +X. Each candidate starts here and is expected to leave.
START_X = 0


def strip(text):
    return re.sub(r"\xa7.", "", text or "")


class Builder:
    def __init__(self, rcon):
        self.rcon = rcon

    def c(self, command):
        return strip(self.rcon.command(command))

    def clear(self, x, z, radius=40):
        self.c(f"fill {x - radius} {BASE_Y - 4} {z - 8} {x + radius} {BASE_Y + 8} {z + 8} air")

    def hold(self, x, z):
        """Force-loads the lane around a candidate so it can run before anybody is near it."""
        self.c(f"forceload add {x - 48} {z - 16} {x + 48} {z + 16}")

    # --- the candidates -------------------------------------------------------------------

    def candidate_a(self, x, z):
        """Two observers back to back between slime — the common two-way design."""
        y = BASE_Y
        self.c(f"setblock {x} {y} {z} minecraft:slime_block")
        self.c(f"setblock {x + 1} {y} {z} minecraft:observer[facing=west]")
        self.c(f"setblock {x + 2} {y} {z} minecraft:slime_block")
        self.c(f"setblock {x + 3} {y} {z} minecraft:sticky_piston[facing=east]")
        self.c(f"setblock {x + 2} {y + 1} {z} minecraft:observer[facing=east]")

    def candidate_b(self, x, z):
        """Piston ahead of the observer rather than behind it."""
        y = BASE_Y
        self.c(f"setblock {x} {y} {z} minecraft:slime_block")
        self.c(f"setblock {x + 1} {y} {z} minecraft:sticky_piston[facing=east]")
        self.c(f"setblock {x + 2} {y} {z} minecraft:slime_block")
        self.c(f"setblock {x + 3} {y} {z} minecraft:observer[facing=west]")
        self.c(f"setblock {x + 1} {y + 1} {z} minecraft:observer[facing=east]")

    def candidate_c(self, x, z):
        """The four-block classic: slime, piston, observer, slime, all in a line."""
        y = BASE_Y
        self.c(f"setblock {x} {y} {z} minecraft:slime_block")
        self.c(f"setblock {x + 1} {y} {z} minecraft:observer[facing=east]")
        self.c(f"setblock {x + 2} {y} {z} minecraft:sticky_piston[facing=west]")
        self.c(f"setblock {x + 3} {y} {z} minecraft:slime_block")
        self.c(f"setblock {x + 3} {y + 1} {z} minecraft:observer[facing=west]")

    def candidate_d(self, x, z):
        """Double sticky pistons facing each other, observers on top — the 'engine' pattern."""
        y = BASE_Y
        self.c(f"setblock {x} {y} {z} minecraft:sticky_piston[facing=east]")
        self.c(f"setblock {x + 1} {y} {z} minecraft:slime_block")
        self.c(f"setblock {x + 2} {y} {z} minecraft:observer[facing=west]")
        self.c(f"setblock {x + 1} {y + 1} {z} minecraft:observer[facing=east]")
        self.c(f"setblock {x} {y + 1} {z} minecraft:slime_block")

    CANDIDATES = ("candidate_a", "candidate_b", "candidate_c", "candidate_d")

    # --- the race -------------------------------------------------------------------------

    def occupied_east_of(self, x, z, reach=120):
        """{@return the furthest x east of `x` holding any non-air block of the machine}"""
        furthest = None
        for probe in range(x, x + reach):
            out = self.c(f"execute if block {probe} {BASE_Y} {z} minecraft:slime_block")
            if "Test passed" in out:
                furthest = probe
        return furthest

    def race(self, seconds=45):
        lanes = []
        for index, name in enumerate(self.CANDIDATES):
            z = LANE_Z + index * CANDIDATE_SPACING
            self.hold(START_X, z)
            self.clear(START_X, z)
            lanes.append((name, z))
        time.sleep(2)

        for name, z in lanes:
            getattr(self, name)(START_X, z)
        print(f"built {len(lanes)} candidates; letting them run {seconds}s")
        time.sleep(seconds)

        results = []
        for name, z in lanes:
            reached = self.occupied_east_of(START_X, z)
            travelled = (reached - START_X) if reached is not None else -1
            results.append((name, z, travelled))
            print(f"  {name}: furthest slime at +{travelled}" if travelled >= 0
                  else f"  {name}: nothing found — it fell apart or never existed")

        movers = [r for r in results if r[2] > 4]
        if not movers:
            print()
            print("REFUSING: no candidate moved. A machine that stands still generates no chunks and "
                  "would have produced a profile indistinguishable from one that flew.")
            return None

        winner = max(movers, key=lambda r: r[2])
        print()
        print(f"winner: {winner[0]} in lane z={winner[1]}, travelled {winner[2]} blocks")
        return winner


def watch(rcon, z, seconds):
    b = Builder(rcon)
    start = b.occupied_east_of(START_X - 20, z, reach=400)
    print(f"start x={start}")
    time.sleep(seconds)
    end = b.occupied_east_of(START_X - 20, z, reach=4000)
    print(f"end   x={end}")
    if start is None or end is None:
        print("lost track of the machine")
        return 1
    print(f"travelled {end - start} blocks in {seconds}s")
    return 0


def main(argv):
    action = argv[0] if argv else "build"
    rcon = Rcon()
    rcon.connect()
    try:
        b = Builder(rcon)
        if action == "build":
            winner = b.race(int(argv[1]) if len(argv) > 1 else 45)
            return 0 if winner else 1
        if action == "watch":
            return watch(rcon, int(argv[1]), int(argv[2]) if len(argv) > 2 else 60)
        raise SystemExit("usage: flyer.py build [seconds] | flyer.py watch <z> [seconds]")
    finally:
        rcon.close()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
