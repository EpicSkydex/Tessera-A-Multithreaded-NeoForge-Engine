"""A and B for the barrier spin, on one server, one world, one load.

The first spin measurement compared 15 443 ms against a 35 393 ms run taken earlier, and it was not
a comparison: the earlier run had `pump never ran` and `chunkWait never ran` while the later one had
40 503 pumped tasks and three million chunk waits. Two different loads with a hopeful subtraction
between them.

So this measures both arms against each other rather than against history. It cannot restart the
server — the spin budget is read once at class load — so the arms come from two runs of this script
with the property set differently, and the script's job is to record *what the load was* precisely
enough that the two arms can be shown to be comparable or thrown away.

    A:  java -Dneoforge.tessera.barrierSpinNanos=0 ...   then  python spin_ab.py A
    B:  java ...                        (1 ms default)   then  python spin_ab.py B

The comparison refuses itself when the two arms disagree about their load. Region task time, entity
count and pumped-task rate all have to line up, because a barrier that shrank because the work shrank
is not a barrier that was fixed.
"""

import json
import pathlib
import re
import sys
import time

from rcon import Rcon

RESULTS = pathlib.Path(__file__).with_name("spin_ab_results.json")

# How far the two arms may differ on load before the comparison is void.
LOAD_TOLERANCE = 0.25


def strip(text):
    return re.sub(r"\xa7.", "", text or "")


def phase(text, name):
    match = re.search(rf"^\s*{name}\s+(\d+)\s+([\d.]+)\s+(\d+)\s+<=(\d+)\s+<=(\d+)", text, re.M)
    if not match:
        return None
    return {
        "count": int(match.group(1)),
        "total_ms": float(match.group(2)),
        "mean_us": int(match.group(3)),
        "p50_us": int(match.group(4)),
        "p95_us": int(match.group(5)),
    }


def measure(seconds):
    rcon = Rcon()
    rcon.connect()
    try:
        def c(command):
            return strip(rcon.command(command))

        entities = c("tessera regions")
        match = re.search(r"regions\s+(\d+)\s+sections\s+(\d+)\s+entities\s+(\d+)", entities)
        if not match:
            raise SystemExit("REFUSING: could not read the partition; there is nothing to measure.")
        regions, sections, entity_count = (int(match.group(i)) for i in (1, 2, 3))
        if regions < 2:
            raise SystemExit(f"REFUSING: {regions} region(s). The barrier only dispatches above one, "
                             f"so this would measure a code path that never ran.")
        # Regions without entities dispatch nothing: runParallel needs countNonEmpty() > 1, and a
        # partition of empty ground satisfies the region check while satisfying nothing else. The
        # first run of this script recorded an arm at entities=0 and then crashed comparing it,
        # which was the kinder of the two failures available to it.
        if entity_count == 0:
            raise SystemExit("REFUSING: two regions and no entities in them. Build the load first "
                             "(barrier_probe.py builds one) — this would time an idle server.")

        c("tessera profile reset")
        print(f"measuring {seconds}s at regions={regions} sections={sections} entities={entity_count}")
        time.sleep(seconds)
        text = c("tessera profile")

        after = c("tessera regions")
        match = re.search(r"entities\s+(\d+)", after)
        entity_after = int(match.group(1)) if match else 0

        arm = {
            "regions": regions,
            "entities_before": entity_count,
            "entities_after": entity_after,
            "barrier": phase(text, "barrier"),
            "barrierIdle": phase(text, "barrierIdle"),
            "barrierSpin": phase(text, "barrierSpin"),
            "regionTask": phase(text, "regionTask"),
            "entities": phase(text, "entities"),
            "queueWait": phase(text, "queueWait"),
            "barrierPump": phase(text, "barrierPump"),
        }
        for key in ("parallelism", "dispatchParallelism"):
            m = re.search(rf"{key}:\s*([-\d.]+)", text)
            if m:
                arm[key] = float(m.group(1))
        m = re.search(r"resolved by spinning:\s*(\d+) of (\d+)", text)
        arm["spin_resolved"] = int(m.group(1)) if m else 0
        arm["barriers_counted"] = int(m.group(2)) if m else 0
        m = re.search(r"budget ([\d.]+) ms", text)
        arm["spin_budget_ms"] = float(m.group(1)) if m else 0.0
        arm["raw"] = text

        # A phase that never ran is an absent measurement, not a zero, and the two must not be
        # allowed to look alike downstream. Refusing here keeps a void arm out of the results file
        # rather than storing nulls for the comparison to trip over — which is how the first run of
        # this script ended, and crashing was the kinder of the two failures available to it.
        for required in ("barrier", "regionTask", "entities"):
            if arm[required] is None:
                raise SystemExit(f"REFUSING: phase '{required}' never ran. There is nothing here to "
                                 f"compare, and an arm recorded now would poison the other one.")
        return arm
    finally:
        rcon.close()


def near(a, b):
    """{@return whether two load figures are close enough for their arms to be compared}"""
    if a == 0 and b == 0:
        return True
    if a == 0 or b == 0:
        return False
    return abs(a - b) / max(a, b) <= LOAD_TOLERANCE


def compare(store):
    a, b = store.get("A"), store.get("B")
    if not a or not b:
        print(f"have: {sorted(store)}. Run the other arm before comparing.")
        return 0

    print()
    print("=== was it the same load? ===")
    checks = [
        ("region task total ms", a["regionTask"]["total_ms"], b["regionTask"]["total_ms"]),
        ("region task count", a["regionTask"]["count"], b["regionTask"]["count"]),
        ("entity CPU ms", a["entities"]["total_ms"], b["entities"]["total_ms"]),
        ("pumped tasks", a["barrierPump"]["count"] if a["barrierPump"] else 0,
         b["barrierPump"]["count"] if b["barrierPump"] else 0),
    ]
    comparable = True
    for label, left, right in checks:
        ok = near(left, right)
        comparable = comparable and ok
        print(f"  {'ok ' if ok else 'NO '} {label:<22} A={left:<12} B={right}")

    print()
    print("=== the barrier ===")
    print(f"  {'':<22} {'A (no spin)':>14} {'B (spin)':>14}")
    for label, key, field in [
        ("barrier total ms", "barrier", "total_ms"),
        ("barrier mean us", "barrier", "mean_us"),
        ("barrier p50 us", "barrier", "p50_us"),
        ("parked total ms", "barrierIdle", "total_ms"),
        ("parked mean us", "barrierIdle", "mean_us"),
        ("parks", "barrierIdle", "count"),
    ]:
        left = a[key][field] if a.get(key) else 0
        right = b[key][field] if b.get(key) else 0
        print(f"  {label:<22} {left:>14} {right:>14}")
    print(f"  {'parallelism':<22} {a.get('parallelism', 0):>14.2f} {b.get('parallelism', 0):>14.2f}")
    print(f"  {'spin resolved':<22} {a.get('spin_resolved', 0):>14} "
          f"{b.get('spin_resolved', 0):>14} of {b.get('barriers_counted', 0)}")

    print()
    if not comparable:
        print("VOID: the arms did not carry the same load, so the difference between them is not "
              "the spin. A barrier that shrank because the work shrank was not fixed.")
        return 1

    left_ms = a["barrier"]["total_ms"]
    right_ms = b["barrier"]["total_ms"]
    if left_ms == 0:
        print("VOID: arm A recorded no barrier at all.")
        return 1
    change = (1 - right_ms / left_ms) * 100
    direction = "reduction" if change > 0 else "INCREASE"
    print(f"VERDICT: barrier wall time {left_ms:.1f} ms -> {right_ms:.1f} ms, "
          f"a {abs(change):.1f}% {direction}")
    return 0


def main(argv):
    if not argv:
        raise SystemExit("usage: spin_ab.py <A|B|compare> [seconds]")
    arm = argv[0].upper()
    store = json.loads(RESULTS.read_text(encoding="utf-8")) if RESULTS.exists() else {}

    if arm == "COMPARE":
        return compare(store)

    if arm not in ("A", "B"):
        raise SystemExit("arm must be A (spin off) or B (spin on)")

    seconds = int(argv[1]) if len(argv) > 1 else 120
    result = measure(seconds)
    budget = result.get("spin_budget_ms", 0.0)
    if arm == "A" and budget != 0.0:
        raise SystemExit(f"REFUSING: arm A must run with the spin off, but the budget is {budget} ms. "
                         f"Restart with -Dneoforge.tessera.barrierSpinNanos=0")
    if arm == "B" and budget == 0.0:
        raise SystemExit("REFUSING: arm B must run with the spin on, but the budget is 0.")

    store[arm] = result
    RESULTS.write_text(json.dumps(store, indent=2), encoding="utf-8")
    print(f"arm {arm} recorded (spin budget {budget} ms)")
    return compare(store) if len(store) == 2 else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
