"""Carries an AFK player across unexplored ground for the length of a run, and watches for defects.

The long run of §4j item 2 wants hours of a real modpack with a real player, and the defects it is
hunting are slow ones. What it does not need is somebody at the keyboard. This glides the player
along a straight line in steps, which generates chunks continuously, keeps the partition admitting
and retiring ground, and leaves the machine to it.

A piston flying machine was the nicer idea and four candidate layouts were built and raced; none of
them flew, so this does the same job by the mechanism the harness already had. The piston-machine
question in TESSERA.md stays open and honest rather than being quietly counted as answered.

Every sixty seconds it records a line: position, partition shape, ownership counters, tracker index,
and the barrier's own numbers. **Any point in the run is therefore a result**, which matters when the
run may be stopped early. It reports the moment a violation, a defect or a divergence appears rather
than at the end, because a defect found at minute 50 and reported at minute 60 is ten minutes of a
server that was already telling you something.

    python afk_voyage.py [minutes] [blocks_per_step] [seconds_per_step]
"""

import math
import re
import sys
import time

from rcon import Rcon

# A heading nobody has walked and nothing has generated, far from spawn and from the measurement
# platforms so the two loads stay separable.
ORIGIN = (180_000, 180_000)
HEADING = (1.0, 0.35)
CRUISE_Y = 210

SNAPSHOT_SECONDS = 60


def strip(text):
    return re.sub(r"\xa7.", "", text or "")


class Voyage:
    def __init__(self, rcon):
        self.rcon = rcon
        self.findings = []
        self.seen = {}

    def c(self, command):
        return strip(self.rcon.command(command))

    def player(self):
        out = self.c("list")
        match = re.search(r"players online:\s*(.*)$", out.strip())
        names = [n.strip() for n in match.group(1).split(",") if n.strip()] if match else []
        return names[0] if names else None

    def position(self, name):
        numbers = re.findall(r"(-?\d+\.?\d*)d", self.c(f"data get entity {name} Pos"))
        return tuple(float(v) for v in numbers[:3]) if len(numbers) >= 3 else None

    def gamemode(self, name):
        """{@return the player's game mode, so the run can hand it back}"""
        out = self.c(f"data get entity {name} playerGameType")
        match = re.search(r":\s*(\d+)", out)
        return {0: "survival", 1: "creative", 2: "adventure", 3: "spectator"}.get(
            int(match.group(1)) if match else 0, "survival")

    def send_home(self, name, home, mode):
        """Puts the passenger back where they were found, whatever else happened."""
        if mode:
            self.c(f"gamemode {mode} {name}")
        if home:
            self.c(f"tp {name} {home[0]:.2f} {home[1]:.2f} {home[2]:.2f}")
        print(f"returned {name} to {home} in {mode}")

    def snapshot(self):
        found = {}
        partition = self.c("tessera partition")
        for key in ("regions", "sections", "liveChunks", "sectionsAdded", "sectionsRemoved",
                    "merges", "splits", "splitsDeferred", "defects", "comparisons", "retired"):
            match = re.search(rf"{key}=(\d+)", partition)
            if match:
                found[key] = int(match.group(1))

        monitor = self.c("tessera monitor")
        match = re.search(r"Violations:\s*(-?\d+) of (-?\d+)", monitor)
        if match:
            found["violations"], found["checks"] = int(match.group(1)), int(match.group(2))
        match = re.search(r"divergen\w*[:\s]+(\d+)", monitor, re.I)
        if match:
            found["divergences"] = int(match.group(1))

        profile = self.c("tessera profile")
        match = re.search(r"resolved by spinning:\s*(\d+) of (\d+)", profile)
        if match:
            found["spun"], found["barriers"] = int(match.group(1)), int(match.group(2))
        match = re.search(r"spin budget:\s*([\d.]+) ms .*?estimate of ([\d.]+) ms", profile)
        if match:
            found["budget_ms"], found["estimate_ms"] = float(match.group(1)), float(match.group(2))
        match = re.search(r"parallelism:\s*([-\d.]+)", profile)
        if match:
            found["parallelism"] = float(match.group(1))
        return found

    def check(self, snap, minute):
        """Reports anything that should stop somebody reading the rest of the run as clean.

        Reports on **change**, not on non-zero. The first version tested `if value:` and turned a
        single violation that appeared at minute 13 and never moved into thirty-seven findings —
        one per snapshot for the rest of the run. A count is a level; an alarm is an event; and a
        summary reading "findings: 37" for one occurrence is the kind of number somebody acts on.
        """
        for key, label in (("violations", "ownership violation"),
                           ("defects", "partition defect"),
                           ("divergences", "tracker divergence")):
            value = snap.get(key, 0)
            previous = self.seen.get(key, 0)
            if value > previous:
                note = f"minute {minute}: {label} count rose {previous} -> {value}"
                self.findings.append(note)
                print(f"  !! {note}")
            self.seen[key] = value


def main(minutes, step_blocks, step_seconds):
    rcon = Rcon()
    rcon.connect()
    voyage = Voyage(rcon)
    # Bound before anything can fail, because the `finally` reads them on every exit path — including
    # the one where there was no passenger to record.
    name, home, home_mode = None, None, None
    try:
        name = voyage.player()
        if not name:
            print("REFUSING: nobody is online. This carries a player; there is no player.")
            return 1
        print(f"passenger: {name}")

        # Where they were and what they were, so the run can put them back. This is somebody's real
        # world, and a harness that leaves its passenger 180 000 blocks from home in the wrong game
        # mode has broken something that no counter in this project would ever report.
        home = voyage.position(name)
        home_mode = voyage.gamemode(name)
        print(f"home: {home} in {home_mode}")

        voyage.c(f"gamemode spectator {name}")
        voyage.c("gamerule doMobSpawning true")

        length = math.hypot(*HEADING)
        unit = (HEADING[0] / length, HEADING[1] / length)
        x, z = ORIGIN
        voyage.c(f"tp {name} {x} {CRUISE_Y} {z}")
        time.sleep(3)

        start_pos = voyage.position(name)
        print(f"departing from {start_pos}")
        voyage.c("tessera profile reset")

        deadline = time.time() + minutes * 60
        next_snapshot = time.time()
        steps = 0
        print(f"cruising {step_blocks} blocks every {step_seconds}s for {minutes} min")
        print(f"{'min':>4} {'x':>9} {'z':>9} {'regions':>8} {'live':>7} {'viol':>5} "
              f"{'defect':>7} {'spun%':>6} {'budget':>7} {'par':>5}")

        while time.time() < deadline:
            x += unit[0] * step_blocks
            z += unit[1] * step_blocks
            voyage.c(f"tp {name} {x:.0f} {CRUISE_Y} {z:.0f}")
            steps += 1

            if time.time() >= next_snapshot:
                next_snapshot += SNAPSHOT_SECONDS
                minute = int((time.time() - (deadline - minutes * 60)) / 60)
                snap = voyage.snapshot()
                voyage.check(snap, minute)
                spun = snap.get("spun", 0)
                barriers = snap.get("barriers", 0)
                print(f"{minute:>4} {x:>9.0f} {z:>9.0f} {snap.get('regions', 0):>8} "
                      f"{snap.get('liveChunks', 0):>7} {snap.get('violations', 0):>5} "
                      f"{snap.get('defects', 0):>7} "
                      f"{(spun * 100 // barriers) if barriers else 0:>6} "
                      f"{snap.get('budget_ms', 0):>7.2f} {snap.get('parallelism', 0):>5.2f}")

            time.sleep(step_seconds)

        end_pos = voyage.position(name)
        travelled = math.dist(start_pos[:1] + start_pos[2:], end_pos[:1] + end_pos[2:]) \
            if start_pos and end_pos else 0.0

        print()
        print(f"travelled {travelled:.0f} blocks over {steps} steps")
        # The load has to have existed. A voyage that never moved would have produced a plausible
        # table of snapshots describing a stationary server.
        if travelled < step_blocks * 2:
            print("REFUSING: the passenger did not move. Everything above describes a still server.")
            return 1

        print(f"findings: {len(voyage.findings)}")
        for note in voyage.findings:
            print(f"  {note}")
        if not voyage.findings:
            print("  none — no ownership violation, partition defect or tracker divergence appeared")
        return 0
    finally:
        # In the finally, so an interrupt or a crash mid-voyage still hands the passenger back.
        try:
            if name:
                voyage.send_home(name, home, home_mode)
        except Exception as problem:  # noqa: BLE001 - reporting beats a silent stranding
            print(f"could not return the passenger: {problem}")
        rcon.close()


if __name__ == "__main__":
    sys.exit(main(
        int(sys.argv[1]) if len(sys.argv) > 1 else 50,
        int(sys.argv[2]) if len(sys.argv) > 2 else 48,
        float(sys.argv[3]) if len(sys.argv) > 3 else 2.5))
