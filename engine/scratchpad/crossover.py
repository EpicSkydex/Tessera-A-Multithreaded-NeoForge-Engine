"""How much work a region must hold before dispatching it beats ticking it serially.

This is the number the whole architecture turns on and nobody has measured it. `parallelism` has been
read at 0.98, 1.43, 1.11, 1.57 and 0.61 in different situations, and every one of those was a single
point with no curve through it. A point cannot say whether the dispatch is too expensive or the
regions were too small, and those are different projects.

So: park two players far enough apart that the partition must make two regions, then raise the entity
load in steps and read the profile at each one. Entity CPU per region on one axis,
`dispatchParallelism` on the other. Where the curve crosses 1.0 is where this engine starts paying
for itself, and everything below that line is a server this design should not be deployed on.

`dispatchParallelism` rather than `parallelism`, because the barrier also runs chunk tasks for
blocked workers and the raw ratio cannot tell that from waiting. Both are recorded; so is the pump
share, so the curve carries the evidence that it is a curve about dispatch.

Every level verifies its own load before and after. A level whose herd died is dropped rather than
plotted - three measurements in this project's history described an empty server convincingly.

    python crossover.py [seconds_per_level]
"""

import json
import re
import sys
import time

from rcon import Rcon

# Two centres far enough apart that regions cannot merge (they absorb within 128 blocks).
SITES = [(0, 0), (4000, 4000)]
PLATFORM_Y = 120
PLATFORM_RADIUS = 24

# Per site. Re-chosen after the spin fix removed a 14.7 ms park from every barrier: the old
# crossing at ~5 ms of entity CPU per region was largely that park, so the range now reaches much
# further down. If the curve is above 1.0 at the bottom rung, the crossing is below anything this
# harness can produce and the adaptive-dispatcher question answers itself.
LEVELS = [2, 8, 24, 60, 150, 300]

MOB = "cow"


def strip(text):
    return re.sub(r"\xa7.", "", text or "")


class Run:
    def __init__(self, rcon):
        self.rcon = rcon

    def c(self, command):
        return strip(self.rcon.command(command))

    def platforms(self):
        for x, z in SITES:
            self.c(f"forceload add {x - PLATFORM_RADIUS} {z - PLATFORM_RADIUS} "
                   f"{x + PLATFORM_RADIUS} {z + PLATFORM_RADIUS}")
        time.sleep(2)
        for x, z in SITES:
            self.c(f"fill {x - PLATFORM_RADIUS} {PLATFORM_Y} {z - PLATFORM_RADIUS} "
                   f"{x + PLATFORM_RADIUS} {PLATFORM_Y} {z + PLATFORM_RADIUS} minecraft:stone")
            self.c(f"fill {x - PLATFORM_RADIUS} {PLATFORM_Y + 1} {z - PLATFORM_RADIUS} "
                   f"{x + PLATFORM_RADIUS} {PLATFORM_Y + 4} {z + PLATFORM_RADIUS} "
                   f"minecraft:stone hollow")

    def clear_mobs(self):
        for x, z in SITES:
            self.c(f"execute positioned {x} {PLATFORM_Y + 1} {z} run "
                   f"kill @e[type={MOB},distance=..{PLATFORM_RADIUS * 4}]")

    def summon(self, per_site):
        for x, z in SITES:
            for i in range(per_site):
                dx = (i % 21) - 10
                dz = (i // 21) - 5
                self.c(f"summon {MOB} {x + dx} {PLATFORM_Y + 1} {z + dz}")

    def herd(self):
        total = 0
        for x, z in SITES:
            out = self.c(f"execute positioned {x} {PLATFORM_Y + 1} {z} "
                         f"if entity @e[type={MOB},distance=..{PLATFORM_RADIUS * 4}]")
            match = re.search(r"count:\s*(\d+)", out)
            if match:
                total += int(match.group(1))
        return total

    def partition(self):
        """{@return regions, sections and entities in the overworld}

        The precondition this run actually has is *two regions holding entities*, which is what
        `runParallel` tests with `countNonEmpty() > 1`. The first version asked for two logged-in
        players instead — a proxy that happened to be true and is not the requirement. Force-loaded
        ground makes regions just as well, and asserting the proxy would refuse a valid run while
        accepting a player parked in a region with nothing in it.
        """
        out = self.c("tessera regions")
        match = re.search(r"regions\s+(\d+)\s+sections\s+(\d+)\s+entities\s+(\d+)", out)
        return tuple(int(match.group(i)) for i in (1, 2, 3)) if match else (0, 0, 0)

    def profile(self):
        return self.c("tessera profile")


def parse(text):
    found = {}
    for key in ("parallelism", "dispatchParallelism", "pumpShare"):
        match = re.search(rf"{key}:\s*([-\d.]+)", text)
        if match:
            found[key] = float(match.group(1))

    # Five parts since the barrier learned to spin. The previous pattern still matched nothing and
    # reported zeros for every part rather than failing, which is a parser that lies quietly - the
    # exact shape of defect this harness exists to catch in the engine.
    match = re.search(r"barrier is:\s*([\d.]+) ms work \(pump\) \+\s*([\d.]+) ms probing \+\s*"
                      r"([\d.]+) ms spinning \+\s*([\d.]+) ms parked \+\s*"
                      r"([\d.]+) ms submit/scan/drain", text)
    if match:
        found["pump_ms"] = float(match.group(1))
        found["probe_ms"] = float(match.group(2))
        found["spin_ms"] = float(match.group(3))
        found["idle_ms"] = float(match.group(4))
        found["residual_ms"] = float(match.group(5))
    elif "barrier is:" in text:
        raise SystemExit("REFUSING: the panel's barrier line no longer matches this parser. "
                         "Reporting zeros for parts that were never read is how a harness lies.")

    match = re.search(r"resolved by spinning:\s*(\d+) of (\d+)", text)
    if match:
        found["spin_resolved"] = int(match.group(1))
        found["barriers_counted"] = int(match.group(2))

    # The median is captured beside the mean because §4f says so: a phase whose mean is dominated
    # by rare enormous samples and one that is uniformly expensive read identically, and they are
    # different problems. The first crossover run recorded only means and could not tell them apart.
    for phase in ("entities", "barrier", "chunkWork", "chunkWait", "blockEntities"):
        match = re.search(rf"^\s*{phase}\s+(\d+)\s+([\d.]+)\s+(\d+)\s+<=(\d+)\s+<=(\d+)",
                          text, re.M)
        if match:
            found[f"{phase}_count"] = int(match.group(1))
            found[f"{phase}_ms"] = float(match.group(2))
            found[f"{phase}_mean_us"] = int(match.group(3))
            found[f"{phase}_p50_us"] = int(match.group(4))
            found[f"{phase}_p95_us"] = int(match.group(5))
    return found


def main(seconds):
    rcon = Rcon()
    rcon.connect()
    run = Run(rcon)
    results = []
    try:
        run.platforms()
        run.clear_mobs()

        regions, sections, _ = run.partition()
        print(f"regions={regions} sections={sections}")
        if regions < 2:
            print(f"REFUSING: {regions} region(s). The barrier only dispatches above one, so every "
                  f"row below would describe a code path that never ran.")
            return 1

        for level in LEVELS:
            run.clear_mobs()
            time.sleep(2)
            run.summon(level)
            time.sleep(4)

            before = run.herd()
            expected = level * len(SITES)
            if before < expected * 0.8:
                print(f"level {level}: herd {before}/{expected} - load never existed, dropping")
                continue

            run.c("tessera profile reset")
            print(f"level {level}: herd {before}, measuring {seconds}s ...")
            time.sleep(seconds)

            text = run.profile()
            after = run.herd()
            if after < expected * 0.8:
                print(f"level {level}: herd fell {before} -> {after}, dropping this level")
                continue

            values = parse(text)
            values["level"] = level
            values["herd_before"] = before
            values["herd_after"] = after
            results.append(values)

            entity_ms = values.get("entities_ms", 0)
            entity_n = values.get("entities_count", 1) or 1
            print(f"  entity CPU/region-tick {entity_ms / entity_n * 1000:.0f} us   "
                  f"parallelism {values.get('parallelism', 0):.2f}   "
                  f"dispatch {values.get('dispatchParallelism', 0):.2f}   "
                  f"pump {values.get('pumpShare', 0):.1f}%")

        print()
        print(f"{'mobs/site':>10} {'entity us':>10} {'ent p50':>9} {'bar us':>9} {'bar p50':>9} "
              f"{'parallel':>9} {'dispatch':>9} {'pump%':>7} {'resid ms':>9}")
        for row in results:
            entity_n = row.get("entities_count", 1) or 1
            print(f"{row['level']:>10} "
                  f"{row.get('entities_ms', 0) / entity_n * 1000:>10.0f} "
                  f"{row.get('entities_p50_us', 0):>9} "
                  f"{row.get('barrier_mean_us', 0):>9} "
                  f"{row.get('barrier_p50_us', 0):>9} "
                  f"{row.get('parallelism', 0):>9.2f} "
                  f"{row.get('dispatchParallelism', 0):>9.2f} "
                  f"{row.get('pumpShare', 0):>7.1f} "
                  f"{row.get('residual_ms', 0):>9.1f}")

        with open("crossover_results.json", "w", encoding="utf-8") as handle:
            json.dump(results, handle, indent=2)
        print("\nwritten to crossover_results.json")
        return 0
    finally:
        rcon.close()


if __name__ == "__main__":
    sys.exit(main(int(sys.argv[1]) if len(sys.argv) > 1 else 180))
