"""Measures what the region barrier's wall time is actually made of.

`parallelism` — entity CPU time over barrier wall time — read 0.61 in the first two-player run and
could not be acted on, because `BARRIER` is timed around `RegionTickScheduler.runAndAwait` and that
call both waits for the workers and runs chunk tasks on behalf of workers blocked on ground only the
server thread can load. Real work sat in the denominator and in neither numerator. "The barrier costs
more than it dispatches" and "the server thread did the workers' chunk loading" were the same number
and they need opposite responses.

The engine now splits that total into pump (work), probe (asking and finding nothing), idle (parked)
and a named residual (submit, future scan, drain). This drives a load that makes the barrier dispatch
and prints the split.

What it refuses to do is report a number from load that was not there. Three measurements in this
project's history looked entirely plausible and described an empty server: sixty pigs summoned at
y=200 fell and died, a `run kill` went in where a `run execute if` was meant, and a platform's chunk
had been un-force-loaded hours earlier. So the entity count is asserted before the window opens and
again after it closes, and a run that loses its load says so instead of printing a profile.

    python barrier_probe.py [seconds]

Set TESSERA_SERVER to the server directory first; it reads the RCON port and password from that
server's own server.properties, and pointing it at the wrong one measures a server nobody is on.
"""

import re
import sys
import time

from rcon import Rcon

# Far enough apart that the partition cannot merge them: regions absorb anything within one section
# (128 blocks), so two centres 6 000 blocks apart are two regions by construction.
SITES = [(0, 0), (6000, 6000)]

PLATFORM_Y = 120
PLATFORM_RADIUS = 16
MOBS_PER_SITE = 60

# Cows rather than the pigs of the run that measured nothing: they do not burn in daylight, they do
# not despawn, and they path, so they are entity work rather than entity presence.
MOB = "cow"


def strip(text):
    return re.sub(r"\xa7.", "", text or "")


def build(rcon):
    """Puts a platform and a herd on each site, and leaves the ground force-loaded."""
    for x, z in SITES:
        rcon.command(f"forceload add {x - PLATFORM_RADIUS} {z - PLATFORM_RADIUS} "
                     f"{x + PLATFORM_RADIUS} {z + PLATFORM_RADIUS}")
    time.sleep(2)

    for x, z in SITES:
        rcon.command(f"fill {x - PLATFORM_RADIUS} {PLATFORM_Y} {z - PLATFORM_RADIUS} "
                     f"{x + PLATFORM_RADIUS} {PLATFORM_Y} {z + PLATFORM_RADIUS} minecraft:stone")
        # Walls, so nothing wanders off the edge and turns the load into a fall.
        rcon.command(f"fill {x - PLATFORM_RADIUS} {PLATFORM_Y + 1} {z - PLATFORM_RADIUS} "
                     f"{x + PLATFORM_RADIUS} {PLATFORM_Y + 3} {z + PLATFORM_RADIUS} "
                     f"minecraft:stone hollow")

    for x, z in SITES:
        for i in range(MOBS_PER_SITE):
            dx = (i % 9) - 4
            dz = (i // 9) - 3
            rcon.command(f"summon {MOB} {x + dx} {PLATFORM_Y + 1} {z + dz}")


def herd(rcon):
    """{@return how many of our mobs are alive across both sites}

    Counts with `execute if entity`, which reports a count and changes nothing. An earlier version
    of this counted by teleporting the herd to one block and reading how many moved — which would
    have piled sixty cows onto a single column and measured a load it had itself destroyed. A
    verifier that alters what it verifies is worse than no verifier.
    """
    total = 0
    for x, z in SITES:
        out = strip(rcon.command(
            f"execute positioned {x} {PLATFORM_Y + 1} {z} "
            f"if entity @e[type={MOB},distance=..{PLATFORM_RADIUS * 3}]"))
        match = re.search(r"count:\s*(\d+)", out)
        if match:
            total += int(match.group(1))
    return total


def profile(rcon):
    return strip(rcon.command("tessera profile"))


def parse_pairs(text):
    """Pulls the numbers this measurement turns on out of the panel."""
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

    match = re.search(r"barrier\s+(\d+)\s+([\d.]+)", text)
    if match:
        found["barrier_count"] = int(match.group(1))
        found["barrier_ms"] = float(match.group(2))

    return found


def main(seconds):
    rcon = Rcon()
    rcon.connect()
    try:
        print("building load ...")
        build(rcon)
        time.sleep(5)

        before = herd(rcon)
        print(f"herd before: {before}")
        if before < MOBS_PER_SITE:
            print("REFUSING: the load is not there. A profile from an empty server looks exactly "
                  "like a profile from a busy one.")
            return 1

        regions = strip(rcon.command("tessera regions"))
        print(regions.splitlines()[1] if len(regions.splitlines()) > 1 else regions)

        rcon.command("tessera profile reset")
        print(f"measuring for {seconds}s ...")
        time.sleep(seconds)

        text = profile(rcon)
        after = herd(rcon)
        print(f"herd after: {after}")
        if after < MOBS_PER_SITE:
            print("REFUSING: the load died during the window. Everything above the line is void.")
            return 1

        print()
        print(text)

        values = parse_pairs(text)
        if values.get("barrier_count", 0) == 0:
            print("REFUSING: the barrier never dispatched, so nothing here says anything about it. "
                  "runParallel needs more than one region holding entities.")
            return 1

        print()
        print(f"  barrier {values.get('barrier_ms', 0):.1f} ms over "
              f"{values.get('barrier_count', 0)} dispatches")
        print(f"  of which pump {values.get('pump_ms', 0):.1f} ms  "
              f"probe {values.get('probe_ms', 0):.1f} ms  "
              f"idle {values.get('idle_ms', 0):.1f} ms  "
              f"residual {values.get('residual_ms', 0):.1f} ms")
        print(f"  parallelism {values.get('parallelism', 0):.2f} -> "
              f"dispatchParallelism {values.get('dispatchParallelism', 0):.2f} "
              f"at pumpShare {values.get('pumpShare', 0):.1f}%")
        return 0
    finally:
        rcon.close()


if __name__ == "__main__":
    sys.exit(main(int(sys.argv[1]) if len(sys.argv) > 1 else 120))
