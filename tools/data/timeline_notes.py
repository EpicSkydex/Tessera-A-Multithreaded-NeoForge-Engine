"""One paragraph per day for the timeline page.  Facts come from the commit messages and the handovers."""

DAYS = {
    "2026-07-28": {
        "title": "a regionised engine, from nothing to a catalogue of shared state",
        "body": (
            "<p>The first commit introduces the whole ownership model: regions, claims, the region tick loop and "
            "Stage-1 barrier parallelism. The rest of the day is the <strong>Slice 14</strong> catalogue — sorting every "
            "piece of level-wide bookkeeping by what it <em>is</em> (tick-local, region-lifetime, identity-keyed, persistent) "
            "and giving each the matching mechanism. Slice 14.5 makes the identity indices lock-free, and a modpack boot "
            "promptly dies in 40 s because a private field's type was changed (<a href=\"findings.html#f06\">F06</a>); "
            "the day ends with a test that would have caught it.</p>"
        ),
    },
    "2026-07-29": {
        "title": "the modpack pushes back",
        "body": (
            "<p>Phase 5: the 212-mod pack. C2ME's thread assertions are taught about region claims, a counter that "
            "measured two different things is split, the chunk executor's self-deadlock is fixed, and the barrier learns "
            "to wait by working. Payloads that run off the server thread are <em>named at boot</em> instead of forced onto it. "
            "A mod-author guide is written (<a href=\"findings.html#f07\">F07</a>, <a href=\"findings.html#f09\">F09</a>, "
            "<a href=\"findings.html#f21\">F21</a>).</p>"
        ),
    },
    "2026-07-30": {
        "title": "assimilation, shadow mode, and a new name",
        "body": (
            "<p>Companion mod Phase 2 lands: the optimizer guard, the call-site verifier, the live monitor. In the fork, "
            "the first <em>assimilation</em> of an optimizer feature (Lithium's active navigations), the discovery that "
            "sectioned inboxes were never drained (<a href=\"findings.html#f10\">F10</a>), and the first two steps of the "
            "tracker index with its shadow mode (<a href=\"findings.html#f11\">F11</a>). The engine is renamed "
            "<strong>Tessera</strong> across 111 files. Then ATM10 dies at class load because the navigation change "
            "deleted an instruction Immersive Engineering injects on (<a href=\"findings.html#f05\">F05</a>), "
            "and the Phase 3 handover and an isolated ATM10 sandbox are written.</p>"
        ),
    },
    "2026-07-31": {
        "title": "the shadow compares for the first time, and is wrong",
        "body": (
            "<p>Spawn routing is added. The first run with <code>trackerShadow=true</code> and a real player stops the "
            "server within 400 ms of the join, and the next hours are three defects in a row, two of them introduced by the "
            "fix for the first (<a href=\"findings.html#f11\">F11</a>). The sandbox sync script is also found to be "
            "deleting Minecraft's own libraries along with the engine.</p>"
        ),
    },
    "2026-08-01": {
        "title": "the partition only ever grew",
        "body": (
            "<p>A counter for sections added <em>and removed</em> shows 105 and 0. Three layered defects follow: an unload "
            "event that never arrives, admission and release on different predicates, and ground adopted off a stale "
            "ticker list (<a href=\"findings.html#f12\">F12</a>). By the evening the migration paths run on real data, "
            "predicted to the digit.</p>"
        ),
    },
    "2026-08-02": {
        "title": "soak, profiler, and a retry deleted before it shipped",
        "body": (
            "<p>400 corridor cycles unattended. The first tick profiler (<a href=\"findings.html#f17\">F17</a>), the "
            "<code>addEntity</code> violations attributed to a delivery path, and the bounded retry written for them "
            "removed again once it turned out it could never fire (<a href=\"findings.html#f13\">F13</a>).</p>"
        ),
    },
    "2026-08-05": {
        "title": "two players, and the engine documented as a whole",
        "body": (
            "<p>The harness is pointed at a server explicitly (reading the wrong <code>server.properties</code> had cost an "
            "evening). Two players in the clean room: the shadow holds, and <code>parallelism</code> comes out at 0.61. "
            "<code>TESSERA.md</code> is written.</p>"
        ),
    },
    "2026-08-06": {
        "title": "the barrier was asleep, and a stranger's server finds the worst bug",
        "body": (
            "<p>The busiest day (17 engine commits). The barrier is split into pump, probe, idle and residual, a diagnostic "
            "verdict that must be able to say <em>neither</em> finds a 14.7 ms sleep in every barrier, and spin-then-park removes "
            "92 % of barrier time (<a href=\"findings.html#f18\">F18</a>). A 50-minute run on 451 mods shows the split "
            "mattering (<a href=\"findings.html#f19\">F19</a>). Then the third-party three-player run crashes in "
            "<code>PoiManager</code> (<a href=\"findings.html#f14\">F14</a>). By night the race is counted at five doors, "
            "classified against the claim, and repaired once five million accesses say how "
            "(<a href=\"findings.html#f15\">F15</a>).</p>"
        ),
    },
    "2026-08-07": {
        "title": "the last two commits",
        "body": (
            "<p>The other three level-wide structures — <code>StructureCheck</code>, <code>Raids</code>, <code>LevelTicks</code> — are "
            "repaired, and the first run with per-structure counters shows that two of those three repairs were never "
            "exercised (<a href=\"findings.html#f16\">F16</a>). <strong>This is where development stopped.</strong> "
            "<code>GameEventDispatcher</code> and <code>EndDragonFight</code> remain unrepaired, and the multiplayer "
            "question remains unanswered.</p>"
        ),
    },
}
