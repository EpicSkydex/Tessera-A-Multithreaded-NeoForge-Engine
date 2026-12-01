"""Two villages, two regions, and the counter that decides how PoiManager gets repaired.

The POI structures are level-wide containers holding position-keyed contents. Whether the contents
are already partitioned decides the fix: if every violating access names ground the calling worker
already owns, the container partitions like the tracker index and nothing has to be posted; if some
fall outside, they need the inbox. `levelWideAccessesInClaim` beside `levelWideAccessesOutsideClaim`
is that measurement.

The load has to reach all four doors of the distance graph plus the storage under it:

  sectionsToVillage  needs a mob with MoveThroughVillageGoal - zombies and raiders have it, and
                     every synthetic load in this repository used cows, which do not
  setDirty           needs POI blocks placed or broken, so beds and workstations go down live
  getOrLoad          needs POI queries, which villager brains produce continuously
  tick               is the legitimate level-wide path and must stay at zero violations

Two sites 3 200 blocks apart, which is 25 partition sections - far past the merge radius, so they
cannot become one region. Both are force-loaded, because without a second *populated* region the
barrier has nothing to dispatch and the run says nothing (the same trap as the fifty-minute voyage).

Everything is built on a stone platform at a fixed height rather than on the ground, so no step
depends on guessing terrain height on a modpack's world generator.
"""

import re
import sys
import time

from rcon import Rcon

# Far enough apart that no merge radius can join them: 3 200 blocks is 25 sections.
SITES = [(0, 0), (3200, 3200)]
PLATFORM_Y = 100
PLATFORM_RADIUS = 24
VILLAGERS_PER_SITE = 12
ZOMBIES_PER_SITE = 12
SAMPLE_SECONDS = 30
SAMPLES = 10


def strip(text):
    return re.sub(r"\xa7.", "", text or "")


def grab(pattern, text, cast=int, default=None):
    match = re.search(pattern, text)
    if not match:
        return default
    # Spaces as well as commas: the panel prints plain digits but the shutdown summary groups them,
    # and a parser that only handles one of the two reports zero on the other - which reads exactly
    # like a clean run.
    return cast(match.group(1).replace(",", "").replace(" ", ""))


def build_site(c, x, z):
    """A platform, a village worth of POI blocks, villagers to query them, zombies to walk to them."""
    c("forceload add %d %d %d %d" % (x - PLATFORM_RADIUS, z - PLATFORM_RADIUS,
                                     x + PLATFORM_RADIUS, z + PLATFORM_RADIUS))
    c("fill %d %d %d %d %d %d stone" % (x - PLATFORM_RADIUS, PLATFORM_Y, z - PLATFORM_RADIUS,
                                        x + PLATFORM_RADIUS, PLATFORM_Y, z + PLATFORM_RADIUS))
    c("fill %d %d %d %d %d %d air" % (x - PLATFORM_RADIUS, PLATFORM_Y + 1, z - PLATFORM_RADIUS,
                                      x + PLATFORM_RADIUS, PLATFORM_Y + 4, z + PLATFORM_RADIUS))

    # A bell is the village meeting point - it is what makes sectionsToVillage answer anything other
    # than "no village here", and without one the distance graph is never asked to propagate.
    c("setblock %d %d %d bell" % (x, PLATFORM_Y + 1, z))

    # Workstations and beds, spread over several vanilla POI sections so the graph has to propagate
    # across them rather than resolving inside one.
    stations = ["composter", "barrel", "smoker", "cartography_table", "loom", "fletching_table",
                "brewing_stand", "blast_furnace", "smithing_table", "grindstone", "lectern", "stonecutter"]
    for index, block in enumerate(stations):
        bx = x + (index % 4) * 8 - 12
        bz = z + (index // 4) * 8 - 8
        c("setblock %d %d %d %s" % (bx, PLATFORM_Y + 1, bz, block))
        c("setblock %d %d %d white_bed[part=foot,facing=east]" % (bx + 2, PLATFORM_Y + 1, bz))
        c("setblock %d %d %d white_bed[part=head,facing=east]" % (bx + 3, PLATFORM_Y + 1, bz))

    for index in range(VILLAGERS_PER_SITE):
        vx = x + (index % 4) * 6 - 9
        vz = z + (index // 4) * 6 - 6
        # Invulnerable, because the zombies below are here to run MoveThroughVillageGoal and not to
        # end the run. A load that eats its own villagers in the first two minutes measures the
        # first two minutes.
        c('summon villager %d %d %d {PersistenceRequired:1b,Invulnerable:1b,VillagerData:{profession:"minecraft:none",level:1,type:"minecraft:plains"}}'
          % (vx, PLATFORM_Y + 2, vz))

    # Zombies carry MoveThroughVillageGoal, which is the goal in the crash. NoAI would defeat the
    # point - they have to run their goal selector.
    for index in range(ZOMBIES_PER_SITE):
        zx = x + (index % 4) * 6 - 9
        zz = z + (index // 4) * 6 + 12
        c("summon zombie %d %d %d {PersistenceRequired:1b,IsBaby:0b}" % (zx, PLATFORM_Y + 2, zz))


def main():
    rcon = Rcon()
    rcon.connect()
    try:
        def c(command):
            return strip(rcon.command(command))

        print("preparing", flush=True)
        # The world persists between runs, so the mobs from the previous one are still standing in
        # it. Clearing them first is what makes two runs comparable: an A/B whose B has twice the
        # load is not an A/B, and this project has a rule about asserting the load is equal before
        # a comparison counts.
        c("kill @e[type=villager]")
        c("kill @e[type=zombie]")
        c("gamerule doDaylightCycle false")
        # Natural spawning ON from build 21.1.323. It was off while POI was the only subject, to
        # keep the load known; StructureCheck is reached mainly through SpawnPlacements - the rules
        # that ask whether a chunk holds a fortress or a swamp hut before a monster may appear there -
        # so switching it off would have measured that path at zero and called it clean.
        c("gamerule doMobSpawning true")
        c("gamerule randomTickSpeed 3")
        c("gamerule doFireTick false")
        c("time set night")                 # zombies do not burn, and villagers seek their beds
        c("difficulty normal")

        for x, z in SITES:
            print("building site at %d, %d" % (x, z), flush=True)
            build_site(c, x, z)

        c("tessera profile reset")

        header = ("sec", "regions", "lwViol", "lwChecks", "inClaim", "outside", "ownViol", "barriers", "par")
        print("\n%5s %8s %9s %10s %9s %9s %8s %9s %6s" % header, flush=True)

        for index in range(SAMPLES):
            time.sleep(SAMPLE_SECONDS)
            monitor = c("tessera monitor")
            profile = c("tessera profile")

            # Pulled out before formatting: f-strings on this interpreter cannot carry backslashes.
            regions = grab(r"Regions:\s*(\d+)", monitor, default=-1)
            lw_viol = grab(r"Level-wide state:\s*([\d ,]+?)\s+of", monitor, default=-1)
            lw_checks = grab(r"Level-wide state:.*?of\s*([\d ,]+?)\s+check", monitor, default=-1)
            own_viol = grab(r"Violations:\s*([\d ,]+?)\s+of", monitor, default=-1)
            barriers = grab(r"[Bb]arriers?:?\s*([\d ,]+)", monitor, default=-1)
            par = grab(r"parallelism[:\s]+([\d.]+)", profile, cast=float, default=-1.0)
            in_claim = grab(r"in claim[:\s]+([\d ,]+)", monitor, default=-1)
            outside = grab(r"outside[:\s]+([\d ,]+)", monitor, default=-1)

            print("%5d %8d %9d %10d %9d %9d %8d %9d %6.2f"
                  % ((index + 1) * SAMPLE_SECONDS,
                     regions, lw_viol, lw_checks, in_claim, outside, own_viol, barriers, par),
                  flush=True)

        print("\n--- monitor ---\n" + c("tessera monitor"), flush=True)
        print("\n--- profile ---\n" + c("tessera profile"), flush=True)
        print("\n--- regions ---\n" + c("tessera regions"), flush=True)
    finally:
        rcon.close()


if __name__ == "__main__":
    main()
