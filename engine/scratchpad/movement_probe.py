"""What the barrier is made of while players generate chunks — the §4i situation, instrumented.

The two-player run of 2026-08-02 reported `parallelism` 0.61 with 3 831 chunk tasks pumped by the
barrier, and could not say whether that meant the dispatch was wasteful or the server thread had
spent the tick loading the workers' chunks. The engine now times the pumping apart from the waiting.
This is the run that reads it under the load that produced the ambiguity: two players moving through
ungenerated ground.

The load here is the players, which makes it the one load this harness cannot create or verify by
counting entities. So it verifies movement instead, from three directions that would have to fail
together for a still server to look like a moving one:

    live chunks changing      ground entering and leaving the partition
    sections added/removed    the partition actually churning
    players' own coordinates  read at both ends, and a distance of zero is a refusal

A profile taken while nobody moved would look entirely reasonable and describe an idle server, which
is the mistake §4f names three times.

    python movement_probe.py [seconds]
"""

import math
import re
import sys
import time

from rcon import Rcon


def strip(text):
    return re.sub(r"\xa7.", "", text or "")


class Probe:
    def __init__(self, rcon):
        self.rcon = rcon

    def c(self, command):
        return strip(self.rcon.command(command))

    def players(self):
        out = self.c("list")
        match = re.search(r"players online:\s*(.*)$", out.strip())
        if not match or not match.group(1).strip():
            return []
        return [name.strip() for name in match.group(1).split(",") if name.strip()]

    def position(self, player):
        out = self.c(f"data get entity {player} Pos")
        numbers = re.findall(r"(-?\d+\.?\d*)d", out)
        return tuple(float(value) for value in numbers[:3]) if len(numbers) >= 3 else None

    def partition(self):
        out = self.c("tessera partition")
        found = {}
        for key in ("liveChunks", "sectionsAdded", "sectionsRemoved"):
            match = re.search(rf"{key}=(\d+)", out)
            if match:
                found[key] = int(match.group(1))
        return found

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

    match = re.search(r"pumpShare:.*?(\d+) tasks", text)
    if match:
        found["pumped_tasks"] = int(match.group(1))

    for phase in ("entities", "barrier", "chunkWork", "chunkWait", "barrierPump"):
        match = re.search(rf"^\s*{phase}\s+(\d+)\s+([\d.]+)\s+(\d+)", text, re.M)
        if match:
            found[f"{phase}_count"] = int(match.group(1))
            found[f"{phase}_ms"] = float(match.group(2))
    return found


def main(seconds):
    rcon = Rcon()
    rcon.connect()
    probe = Probe(rcon)
    try:
        names = probe.players()
        print(f"players: {names}")
        if len(names) < 2:
            print("REFUSING: this measures two players moving. There are not two players.")
            return 1

        start_pos = {name: probe.position(name) for name in names}
        start_part = probe.partition()
        probe.c("tessera profile reset")

        print(f"MOVE NOW - flying or running in opposite directions, for {seconds}s")
        time.sleep(seconds)

        text = probe.profile()
        end_pos = {name: probe.position(name) for name in names}
        end_part = probe.partition()

        moved = {}
        for name in names:
            a, b = start_pos.get(name), end_pos.get(name)
            moved[name] = math.dist(a, b) if a and b else 0.0

        print()
        for name in names:
            print(f"  {name} moved {moved[name]:.0f} blocks")
        churn = {key: end_part.get(key, 0) - start_part.get(key, 0) for key in end_part}
        print(f"  partition churn: {churn}")

        # min, not max. The first version asked whether *anybody* moved and passed a run in which
        # <other-player> travelled 3 blocks and <player-2> 3 283 - billed as two players moving, and
        # it was one. A guard that passes for the wrong reason is the thing this file is about.
        if min(moved.values(), default=0.0) < 200:
            still = [name for name, distance in moved.items() if distance < 200]
            print(f"REFUSING: {', '.join(still)} did not move. A profile from a still server looks "
                  f"exactly like a profile from a moving one - that is the whole of §4f. Nothing "
                  f"below this line is a two-player measurement.")
            return 1

        values = parse(text)
        print()
        print(text)
        print()
        print(f"  pumped {values.get('pumped_tasks', 0)} tasks costing "
              f"{values.get('pump_ms', 0):.1f} ms of a {values.get('barrier_ms', 0):.1f} ms barrier")
        if values.get("pumped_tasks"):
            per = values.get("pump_ms", 0) * 1000.0 / values["pumped_tasks"]
            print(f"  that is {per:.1f} us per pumped task")
        print(f"  parallelism {values.get('parallelism', 0):.2f} -> "
              f"dispatchParallelism {values.get('dispatchParallelism', 0):.2f} "
              f"at pumpShare {values.get('pumpShare', 0):.1f}%")
        return 0
    finally:
        rcon.close()


if __name__ == "__main__":
    sys.exit(main(int(sys.argv[1]) if len(sys.argv) > 1 else 300))
