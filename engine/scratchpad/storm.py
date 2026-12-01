"""Reproduces the ownership violations at ServerLevel.addEntity.

The eight that motivated the spawn slice, and the thirty-seven seen on 21.1.288, were all at that one
call site and all appeared during rapid teleporting: chunks load faster than the partition adopts
them, natural spawning starts on ground no region owns yet, and the assertion downstream of the spawn
router reports it.

That assertion cannot say which of two things happened, which is why `unclaimed` is now on the panel
beside `unattributed`:

    no claim held at all        -> unclaimed++,     assertion fails
    claim held, ground unowned  -> unattributed++,  assertion fails
    claim held, ground is ours  -> local++,         assertion passes

So a violation with unattributed flat and unclaimed rising is a different defect from the one §4a
describes, and the two need different answers.

Mob spawning is switched on for the run and back off afterwards: without it there is almost nothing
to spawn on freshly loaded ground, and the scenario measures nothing.

    python teleport_storm.py [jumps] [seconds_between]
"""

import random
import re
import sys
import time

from rcon import Rcon

PLAYER = "EpicSkydex"

# Far from the corridor and from spawn, so every jump lands on ground that has never been generated.
# Unexplored ground is the whole point: the race is between chunk loading and partition adoption.
ORIGIN = (250_000, 250_000)
SPREAD = 40_000

COUNTERS = ("violations", "checks", "local", "unattributed", "unclaimed", "exempt",
            "delivered", "retired", "elsewhere", "routed", "applied")


def read(rcon):
    text = re.sub("§.", "", rcon.command("tessera monitor"))
    values = {}

    match = re.search(r"Violations:\s*(-?\d+) of (-?\d+) check", text)
    if match:
        values["violations"], values["checks"] = int(match.group(1)), int(match.group(2))

    match = re.search(r"Spawns:\s*(-?\d+)/(-?\d+) routed .*?Local:\s*(-?\d+)\s+"
                      r"Unowned ground:\s*(-?\d+)\s+No claim:\s*(-?\d+)\s+"
                      r"Exempt:\s*(-?\d+)\s+Delivered:\s*(-?\d+)\s+Retired under:\s*(-?\d+)"
                      r"\s+Elsewhere:\s*(-?\d+)", text)
    if match:
        values["applied"] = int(match.group(1))
        values["routed"] = int(match.group(2))
        values["local"] = int(match.group(3))
        values["unattributed"] = int(match.group(4))
        values["unclaimed"] = int(match.group(5))
        values["exempt"] = int(match.group(6))
        values["delivered"] = int(match.group(7))
        values["retired"] = int(match.group(8))
        values["elsewhere"] = int(match.group(9))
        values["elsewhere"] = int(match.group(9))
    return values


def main(jumps, pause):
    random.seed(20260802)

    with Rcon() as rcon:
        if re.search(r"There are 0 of", rcon.command("list")):
            print("[x] nobody online — a teleport storm needs somebody to teleport.")
            return 1

        rcon.command("gamerule doMobSpawning true")
        before = read(rcon)
        print("  before:", " ".join(f"{k}={before.get(k)}" for k in COUNTERS))

        try:
            for jump in range(1, jumps + 1):
                x = ORIGIN[0] + random.randint(-SPREAD, SPREAD)
                z = ORIGIN[1] + random.randint(-SPREAD, SPREAD)

                # Alternating dimensions on purpose. A same-dimension teleport moves the player
                # without re-adding them; a dimension change goes through addDuringTeleport, which
                # reaches addEntity with a ServerPlayer and therefore the one exit that returns
                # without routing. Sixty random jumps in one dimension produced 11 violations once
                # and none the next time — an intermittent race is not something to keep rolling
                # dice against when the suspected path can be driven directly.
                rcon.command(f"execute in minecraft:overworld run tp {PLAYER} {x} 250 {z}")
                time.sleep(pause)

                if jump % 10 == 0:
                    now = read(rcon)
                    print(f"  jump {jump:3d}/{jumps}  " +
                          " ".join(f"{k}={now.get(k)}" for k in COUNTERS), flush=True)
        finally:
            rcon.command("gamerule doMobSpawning false")

        after = read(rcon)
        print("\n  after :", " ".join(f"{k}={after.get(k)}" for k in COUNTERS))
        print("\n=== deltas ===")
        for key in COUNTERS:
            if key in before and key in after:
                print(f"  {key:14s} {after[key] - before[key]:+d}")

        gained = after.get("violations", 0) - before.get("violations", 0)
        if gained == 0:
            print("\n  No violations. Either the race is gone or this did not provoke it —")
            print("  check that `local` actually moved, or the run spawned nothing and proves nothing.")
        else:
            reasons = {key: after.get(key, 0) - before.get(key, 0)
                       for key in ("unattributed", "unclaimed", "exempt", "delivered", "retired", "elsewhere")}
            print(f"\n  {gained} violation(s) against every exit that reaches the assertion:")
            for key, value in reasons.items():
                print(f"    {key:14s} +{value}")

            spawnish = reasons["unattributed"] + reasons["unclaimed"] + reasons["delivered"]
            if spawnish == 0 and reasons["exempt"] > 0:
                print("\n  Only `exempt` moved. These are player inserts, not spawns — which is not")
                print("  what the handover says causes them, and needs a different answer.")
            elif spawnish + reasons["exempt"] < gained:
                print("\n  The exits do not account for all of them. Something else reaches that")
                print("  assertion, and it is not this call site's routing.")

    return 0


if __name__ == "__main__":
    count = int(sys.argv[1]) if len(sys.argv) > 1 else 60
    delay = float(sys.argv[2]) if len(sys.argv) > 2 else 3.0
    sys.exit(main(count, delay))
