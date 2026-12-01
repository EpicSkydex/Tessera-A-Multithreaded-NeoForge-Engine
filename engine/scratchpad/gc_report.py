"""Reads `-Xlog:gc*` and says whether the garbage collector is a problem on this server.

This project has published performance figures for months without ever recording a GC number, and
three zero-allocation redesigns were proposed against that absence. The premise is cheap to check
and nobody had checked it.

Two things are separated on purpose:

  boot     the allocation storm of loading 451 mods, which every server pays once and nobody plays
           through. Reporting it as "the GC pauses" would be the loudest number in the file and the
           least relevant one.
  steady   after the boot mark, which is the only part a player is present for.

A pause matters relative to the tick it lands in. Fifty milliseconds is a tick; a 15 ms pause is
thirty per cent of one and a 2 ms pause is noise. So the output is bucketed against the tick budget
rather than averaged into a single figure that hides both ends.
"""

import re
import sys

PAUSE = re.compile(
    r"\[(?P<uptime>[\d.]+)s\].*?GC\((?P<id>\d+)\) Pause (?P<kind>Young|Full|Remark|Cleanup)"
    r"[^\n]*?(?P<before>\d+)M->(?P<after>\d+)M\((?P<heap>\d+)M\)\s+(?P<ms>[\d.]+)ms")


def main(path, boot_ends_at=None):
    events = []
    for line in open(path, encoding="utf-8", errors="replace"):
        match = PAUSE.search(line)
        if match:
            events.append({
                "uptime": float(match.group("uptime")),
                "kind": match.group("kind"),
                "before": int(match.group("before")),
                "after": int(match.group("after")),
                "heap": int(match.group("heap")),
                "ms": float(match.group("ms")),
            })

    if not events:
        print("no GC pauses parsed from %s — either the log format changed or nothing collected" % path)
        return 1

    # The boot mark, if not given: the last pause before the longest quiet stretch in the first
    # half of the run. Loading allocates continuously and then stops; that gap is the boundary.
    if boot_ends_at is None:
        gaps = [(events[i + 1]["uptime"] - events[i]["uptime"], events[i]["uptime"])
                for i in range(len(events) - 1)]
        boot_ends_at = max(gaps)[1] if gaps else 0.0

    for label, sample in (("boot", [e for e in events if e["uptime"] <= boot_ends_at]),
                          ("steady", [e for e in events if e["uptime"] > boot_ends_at])):
        if not sample:
            print("%s: no pauses" % label)
            continue

        pauses = sorted(e["ms"] for e in sample)
        span = sample[-1]["uptime"] - sample[0]["uptime"]
        # Allocation rate: what each collection reclaimed, over the time it covers. Approximate by
        # construction - it ignores what survived - and stated as approximate rather than dressed up.
        reclaimed = sum(e["before"] - e["after"] for e in sample)

        print("\n--- %s (%.0f s, boundary at %.1f s) ---" % (label, span, boot_ends_at))
        print("  %d pauses: %s" % (len(sample), ", ".join(
            "%d %s" % (sum(1 for e in sample if e["kind"] == k), k)
            for k in ("Young", "Full", "Remark", "Cleanup")
            if any(e["kind"] == k for e in sample))))
        print("  ms: p50 %.1f  p95 %.1f  max %.1f  total %.0f" % (
            pauses[len(pauses) // 2], pauses[int(len(pauses) * 0.95)], pauses[-1], sum(pauses)))
        if span > 0:
            print("  %.2f %% of wall time in GC, %.1f collections/min, ~%.0f MB/s reclaimed"
                  % (sum(pauses) / (span * 1000) * 100, len(sample) / span * 60, reclaimed / span))
        print("  against a 50 ms tick: %d pauses over 10 ms, %d over 25 ms, %d over 50 ms"
              % (sum(1 for p in pauses if p > 10), sum(1 for p in pauses if p > 25),
                 sum(1 for p in pauses if p > 50)))
        print("  heap after collection: %d MB -> %d MB of %d MB"
              % (sample[0]["after"], sample[-1]["after"], sample[-1]["heap"]))

    return 0


if __name__ == "__main__":
    path = sys.argv[1] if len(sys.argv) > 1 else r"C:\Users\Admin\Desktop\TESSERA_TEST_ENV\logs\gc.log"
    boundary = float(sys.argv[2]) if len(sys.argv) > 2 else None
    sys.exit(main(path, boundary))
