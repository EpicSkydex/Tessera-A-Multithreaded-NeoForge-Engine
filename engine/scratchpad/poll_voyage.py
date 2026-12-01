"""Reads the voyage from outside, because the voyage's own output is buffered until it ends.

A 50-minute run whose numbers only appear at minute 50 is a black box for 49 of them, and any of
those minutes could be the one that matters. This asks the server directly instead.

Values are pulled out before they are formatted: f-string expressions cannot carry backslashes on
this interpreter, and the first version of this poller died on its own regex at line 18 — after the
voyage had already started, which is the worst moment for a watcher to be the thing that breaks.
"""

import re
import sys
import time

from rcon import Rcon

PLAYER = "EpicSkydex"
SAMPLES = 11
GAP_SECONDS = 285


def strip(text):
    return re.sub(r"\xa7.", "", text or "")


def grab(pattern, text, cast=int, default=0):
    match = re.search(pattern, text)
    return cast(match.group(1)) if match else default


def main():
    rcon = Rcon()
    rcon.connect()
    try:
        def c(command):
            return strip(rcon.command(command))

        header = ("min", "x", "regions", "live", "viol", "checks", "defect", "spun%", "budget", "par")
        print("%4s %9s %8s %7s %5s %10s %7s %6s %7s %5s" % header)
        sys.stdout.flush()

        for index in range(SAMPLES):
            partition = c("tessera partition")
            monitor = c("tessera monitor")
            profile = c("tessera profile")
            coords = re.findall(r"(-?\d+\.?\d*)d", c("data get entity %s Pos" % PLAYER))

            x = round(float(coords[0])) if coords else 0
            regions = grab(r"regions=(\d+)", partition)
            live = grab(r"liveChunks=(\d+)", partition)
            defects = grab(r"defects=(\d+)", partition)
            violations = grab(r"Violations:\s*(-?\d+)", monitor)
            checks = grab(r"Violations:\s*-?\d+ of (\d+)", monitor)
            spun = grab(r"resolved by spinning:\s*(\d+)", profile)
            total = grab(r"resolved by spinning:\s*\d+ of (\d+)", profile)
            budget = grab(r"spin budget:\s*([\d.]+)", profile, float, 0.0)
            parallelism = grab(r"parallelism:\s*([-\d.]+)", profile, float, 0.0)

            print("%4d %9d %8d %7d %5d %10d %7d %6d %7.2f %5.2f" % (
                index * 5, x, regions, live, violations, checks, defects,
                (spun * 100 // total) if total else 0, budget, parallelism))
            sys.stdout.flush()

            if violations or defects:
                print("  !! a counter that should stay at zero has moved")
                sys.stdout.flush()

            if index < SAMPLES - 1:
                time.sleep(GAP_SECONDS)
        return 0
    finally:
        rcon.close()


if __name__ == "__main__":
    sys.exit(main())
