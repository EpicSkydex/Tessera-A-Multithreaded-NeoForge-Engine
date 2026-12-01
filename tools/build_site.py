"""Build the static site: wrap tools/pages/*.html in the shared layout and write them to the repo root.

    python tools/make_manifest.py     # refresh assets/manifest.json
    python tools/build_site.py        # write index.html, findings.html, ...

Standard library only.  Fragments may use these tokens:

    {{stat:KEY}}     a number counted from assets/manifest.json
    {{svg:NAME}}     a generated figure (mosaic, crossover, ab, barrier)
    {{timeline}}     the day-by-day history built from tools/data/*_log.txt
    {{findings}}     the findings table of contents + articles from tools/data/findings.py
"""

from __future__ import annotations

import collections
import html
import json
import math
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools", "data"))

import findings as findings_data  # noqa: E402
import timeline_notes  # noqa: E402

SITE_NAME = "Tessera"
SOURCE_FILES = len(json.load(open(os.path.join(ROOT, "assets", "manifest.json"), encoding="utf-8"))["files"])
BUILT = "2026-12-01"

PAGES = [
    ("index", "Overview"),
    ("architecture", "Architecture"),
    ("findings", "Findings"),
    ("measurements", "Measurements"),
    ("compatibility", "Mods"),
    ("timeline", "Timeline"),
    ("source", "Source"),
    ("docs", "Documents"),
    ("build", "Build & run"),
    ("about", "About"),
]

NOTICE = (
    '<div class="flash" role="note"><strong>Work in progress — not fully playable yet.</strong> '
    "It already boots and ticks a 451-mod "
    "pack in parallel in tests, but it has not been proven in long real-player sessions, so it is not ready "
    'for a production server. <a href="about.html#read-first">What works and what does not →</a></div>'
)


# --------------------------------------------------------------------------------------------
# generated figures
# --------------------------------------------------------------------------------------------

def brand_svg() -> str:
    cells = []
    palette = ["var(--r0)", "var(--r0)", "var(--r1)", "var(--r0)", "var(--r2)", "var(--r1)", "var(--r2)", "var(--r2)", "var(--r1)"]
    for i, fill in enumerate(palette):
        x, y = (i % 3) * 9 + 1, (i // 3) * 9 + 1
        cells.append(f'<rect x="{x}" y="{y}" width="7.5" height="7.5" rx="1.6" fill="{fill}"/>')
    return '<svg viewBox="0 0 28 28" aria-hidden="true">' + "".join(cells) + "</svg>"


MOSAIC_MASK = [
    "###..#####...........",
    "####..####....###....",
    ".###..#####...####...",
    "..........#...###....",
    ".....###..............",
    "....#####....#####...",
    ".....####....######..",
    "......##.....#####...",
    "......................",
]


def components(mask: list[str]):
    """8-connected components — the merge rule: sections within one section of each other share a region."""
    h, w = len(mask), len(mask[0])
    seen: dict[tuple[int, int], int] = {}
    n = 0
    for y in range(h):
        for x in range(w):
            if mask[y][x] != "#" or (x, y) in seen:
                continue
            stack = [(x, y)]
            seen[(x, y)] = n
            while stack:
                cx, cy = stack.pop()
                for dy in (-1, 0, 1):
                    for dx in (-1, 0, 1):
                        nx, ny = cx + dx, cy + dy
                        if 0 <= nx < w and 0 <= ny < h and mask[ny][nx] == "#" and (nx, ny) not in seen:
                            seen[(nx, ny)] = n
                            stack.append((nx, ny))
            n += 1
    return seen, n


def mosaic_svg() -> str:
    seen, n = components(MOSAIC_MASK)
    size, gap = 26, 5
    h, w = len(MOSAIC_MASK), len(MOSAIC_MASK[0])
    out = [f'<svg viewBox="0 0 {w * (size + gap)} {h * (size + gap)}" role="img" '
           f'aria-label="A grid of world sections. Sections that touch share a colour: each colour is one region, owned by one thread.">']
    for y in range(h):
        for x in range(w):
            px, py = x * (size + gap), y * (size + gap)
            if (x, y) in seen:
                out.append(f'<rect x="{px}" y="{py}" width="{size}" height="{size}" rx="5" fill="var(--r{seen[(x, y)] % 8})"/>')
            else:
                out.append(f'<rect x="{px}" y="{py}" width="{size}" height="{size}" rx="5" fill="var(--tile-off)" opacity=".55"/>')
    out.append("</svg>")
    return "".join(out)


def _fmt(v: float) -> str:
    return f"{v:.1f}".rstrip("0").rstrip(".")


def crossover_svg() -> str:
    # §4k (before the spin) and §4l (after) of HANDOVER_PHASE_3: entity CPU per region (us) -> parallelism
    before = [(2041, 0.61), (2370, 0.46), (3065, 0.71), (4792, 0.90), (8296, 1.42)]
    after = [(296, 1.00), (324, 1.49), (302, 2.14), (609, 2.36), (1279, 1.75), (2600, 1.83)]
    W, H, L, R, T, B = 720, 330, 52, 16, 28, 48
    xmin, xmax = math.log10(200), math.log10(10000)
    ymax = 2.8

    def px(x): return L + (math.log10(x) - xmin) / (xmax - xmin) * (W - L - R)
    def py(y): return T + (1 - y / ymax) * (H - T - B)

    o = [f'<svg viewBox="0 0 {W} {H}" role="img" aria-label="Parallelism against entity CPU per region, before and after the barrier sleep was removed">']
    for yv in (0, 0.5, 1.0, 1.5, 2.0, 2.5):
        o.append(f'<line class="grid-l" x1="{L}" x2="{W - R}" y1="{py(yv):.1f}" y2="{py(yv):.1f}"/>')
        o.append(f'<text class="lbl" x="{L - 8}" y="{py(yv) + 4:.1f}" text-anchor="end">{yv:.1f}</text>')
    for xv in (200, 500, 1000, 2000, 5000, 10000):
        o.append(f'<line class="axis" x1="{px(xv):.1f}" x2="{px(xv):.1f}" y1="{H - B}" y2="{H - B + 5}"/>')
        o.append(f'<text class="lbl" x="{px(xv):.1f}" y="{H - B + 19}" text-anchor="middle">{xv:,}</text>')
    o.append(f'<line class="axis" x1="{L}" x2="{W - R}" y1="{H - B}" y2="{H - B}"/>')
    o.append(f'<line x1="{L}" x2="{W - R}" y1="{py(1.0):.1f}" y2="{py(1.0):.1f}" stroke="var(--red)" stroke-width="1.5" stroke-dasharray="6 4"/>')
    o.append(f'<text class="lbl" x="{W - R - 4}" y="{py(1.0) - 6:.1f}" text-anchor="end" style="fill:var(--red)">1.0 = no better than ticking serially</text>')
    o.append(f'<text class="lbl" x="{(L + W - R) / 2:.1f}" y="{H - 8}" text-anchor="middle">entity CPU per region per tick (µs, log scale)</text>')
    o.append(f'<text class="lbl" transform="translate(14 {(T + H - B) / 2:.1f}) rotate(-90)" text-anchor="middle">parallelism</text>')

    def series(pts, color, label, lx, ly):
        # Points stay in the order they were measured (increasing load step), not sorted by x:
        # entity CPU per region is not monotonic in the step, and sorting would invent a different curve.
        d = " ".join(f"{'M' if i == 0 else 'L'}{px(x):.1f} {py(y):.1f}" for i, (x, y) in enumerate(pts))
        o.append(f'<path d="{d}" fill="none" stroke="{color}" stroke-width="2.4" stroke-linejoin="round"/>')
        for x, y in pts:
            o.append(f'<circle cx="{px(x):.1f}" cy="{py(y):.1f}" r="4.2" fill="{color}"><title>{x:,} µs → {y}</title></circle>')
        o.append(f'<text class="ttl" x="{lx}" y="{ly}" text-anchor="end" style="fill:{color}">{label}</text>')

    series(before, "var(--r1)", "before: barrier parked 14.7 ms per tick (HANDOVER §4k)", W - R - 8, T + 8)
    series(after, "var(--r0)", "after: spin, then park (HANDOVER §4l)", W - R - 8, T + 26)
    o.append(f'<text class="lbl" x="{px(609) + 9:.1f}" y="{py(2.36) + 4:.1f}" text-anchor="start">peak 2.36 (60 mobs/site)</text>')
    o.append("</svg>")
    return "".join(o)


def ab_svg() -> str:
    # A/B on one server, one world, one load (load asserted equal first) — HANDOVER_PHASE_3 §4l
    rows = [
        ("barrier wall time (ms)", 35352.7, 2772.6, "{:,.1f}"),
        ("parks (count)", 2402, 81, "{:,.0f}"),
        ("parallelism", 0.09, 1.07, "{:.2f}"),
    ]
    W, rowh, L = 720, 74, 190
    H = 40 + rowh * len(rows)
    o = [f'<svg viewBox="0 0 {W} {H}" role="img" aria-label="A/B comparison of the barrier with and without the spin">']
    o.append(f'<rect x="{L}" y="10" width="12" height="12" rx="3" fill="var(--r1)"/><text class="lbl" x="{L + 18}" y="20">no spin (barrier parks)</text>')
    o.append(f'<rect x="{L + 190}" y="10" width="12" height="12" rx="3" fill="var(--r0)"/><text class="lbl" x="{L + 208}" y="20">spin, then park</text>')
    for i, (name, a, b, fmt) in enumerate(rows):
        y0 = 40 + i * rowh
        scale = (W - L - 110) / max(a, b)
        o.append(f'<text x="{L - 12}" y="{y0 + 30}" text-anchor="end" style="font-size:13px;font-weight:600">{name}</text>')
        for j, (v, color) in enumerate(((a, "var(--r1)"), (b, "var(--r0)"))):
            by = y0 + j * 28
            o.append(f'<rect x="{L}" y="{by}" width="{max(v * scale, 2):.1f}" height="22" rx="4" fill="{color}"/>')
            o.append(f'<text x="{L + max(v * scale, 2) + 8:.1f}" y="{by + 15}" style="font-size:12px;font-variant-numeric:tabular-nums">{fmt.format(v)}</text>')
    o.append("</svg>")
    return "".join(o)


def barrier_svg() -> str:
    # §4m, 50 minutes, 451 mods: barrier wall time by component (ms)
    parts = [("spinning", 178071, "var(--r0)"), ("pump (chunk work for blocked workers)", 71222, "var(--r1)"),
             ("submit / scan / drain", 20770, "var(--r2)"), ("probing (asked, nothing there)", 10650, "var(--r4)"),
             ("parked", 9074, "var(--r3)")]
    total = sum(p[1] for p in parts)
    W, L, R = 720, 12, 12
    o = [f'<svg viewBox="0 0 {W} 190" role="img" aria-label="What 289,787 ms of barrier wall time was made of over 50 minutes on 451 mods">']
    x = L
    for name, v, color in parts:
        w = (W - L - R) * v / total
        o.append(f'<rect x="{x:.1f}" y="14" width="{max(w - 1.5, 1):.1f}" height="42" rx="5" fill="{color}"><title>{name}: {v:,} ms</title></rect>')
        if w > 52:
            o.append(f'<text x="{x + w / 2:.1f}" y="40" text-anchor="middle" style="font-size:12px;font-weight:700;fill:#fff">{100 * v / total:.1f}%</text>')
        x += w
    ly = 84
    for i, (name, v, color) in enumerate(parts):
        col, row = i % 2, i // 2
        lx, lyy = L + col * 350, ly + row * 26
        o.append(f'<rect x="{lx}" y="{lyy - 11}" width="13" height="13" rx="3" fill="{color}"/>')
        o.append(f'<text x="{lx + 20}" y="{lyy}" style="font-size:12.5px">{name} — <tspan style="font-variant-numeric:tabular-nums">{v:,} ms ({100 * v / total:.1f}%)</tspan></text>')
    o.append("</svg>")
    return "".join(o)


FIGURES = {"mosaic": mosaic_svg, "crossover": crossover_svg, "ab": ab_svg, "barrier": barrier_svg}


# --------------------------------------------------------------------------------------------
# timeline
# --------------------------------------------------------------------------------------------

def read_log(path: str, repo: str):
    rows = []
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.rstrip("\n")
            if not line:
                continue
            h, d, s = line.split("|", 2)
            rows.append((d, h, s, repo))
    return rows


def timeline_html() -> str:
    rows = read_log(os.path.join(ROOT, "tools", "data", "fork_log.txt"), "engine") + \
           read_log(os.path.join(ROOT, "tools", "data", "companion_log.txt"), "companion")
    by_day: dict[str, list] = collections.defaultdict(list)
    for r in rows:
        by_day[r[0]].append(r)
    days = sorted(by_day)

    peak = max(len(by_day[d]) for d in days)
    bars = "".join(
        f'<div style="height:{max(4, 80 * len(by_day[d]) / peak):.0f}px" title="{d}: {len(by_day[d])} commits"><span>{len(by_day[d])}</span></div>'
        for d in days)
    labels = "".join(f"<span>{d[5:]}</span>" for d in days)
    out = [f'<div class="bars" aria-label="Commits per day">{bars}</div><div class="barlabels">{labels}</div>',
           f'<p class="muted small">{len(rows)} commits in {len(days)} days across the two repositories '
           f'({sum(1 for r in rows if r[3] == "engine")} engine, {sum(1 for r in rows if r[3] == "companion")} companion mod).</p>']
    for d in days:
        note = timeline_notes.DAYS.get(d, {})
        items = "".join(
            f'<li><code>{html.escape(h)}</code><span class="repo {"eng" if repo == "engine" else ""}">{"engine" if repo == "engine" else "mod"}</span>'
            f"<span>{html.escape(s)}</span></li>"
            for _, h, s, repo in by_day[d])
        out.append(
            f'<section class="tl-day" id="d{d}"><h3>{html.escape((note.get("title", d))[:1].upper() + (note.get("title", d))[1:])}</h3>'
            f'<div class="meta">{d} · {len(by_day[d])} commits</div>'
            f'<div class="prose">{note.get("body", "")}</div>'
            f'<details><summary class="small muted" style="cursor:pointer">Commits of the day</summary><ul class="commits">{items}</ul></details>'
            "</section>")
    return "\n".join(out)


# --------------------------------------------------------------------------------------------
# findings
# --------------------------------------------------------------------------------------------

TAG_LABEL = {
    "design": "Design", "concurrency": "Concurrency", "compat": "Mod compatibility",
    "measurement": "Measurement", "method": "Method", "mistake": "Our mistakes",
}


def findings_html() -> str:
    items = findings_data.FINDINGS
    toc = "".join(f'<li><a href="#{f["id"].lower()}">{html.escape(f["title"])}</a></li>' for f in items)
    chips = ['<button class="chip" data-tag="all" aria-pressed="true">All ({})</button>'.format(len(items))]
    for tag, label in TAG_LABEL.items():
        n = sum(1 for f in items if tag in f["tags"])
        chips.append(f'<button class="chip" data-tag="{tag}" aria-pressed="false">{label} ({n})</button>')
    arts = []
    for f in items:
        tags = "".join(f'<span class="tag">{TAG_LABEL[t]}</span>' for t in f["tags"])
        dl = []
        for key, label in (("what", "What happened"), ("why", "Why it matters"), ("fix", "What we did"), ("lesson", "Lesson"), ("evidence", "Evidence")):
            if f.get(key):
                dl.append(f"<dt>{label}</dt><dd>{f[key]}</dd>")
        arts.append(
            f'<article class="card finding" id="{f["id"].lower()}" data-tags="{" ".join(f["tags"])}">'
            f'<header><span class="fid">{f["id"]}</span><h3>{html.escape(f["title"])}</h3><span class="tags">{tags}</span></header>'
            f'<p class="muted">{f["summary"]}</p><dl>{"".join(dl)}</dl></article>')
    return (f'<ol class="toc">{toc}</ol><div class="chips" role="group" aria-label="Filter findings">{"".join(chips)}</div>'
            + "\n".join(arts))


# --------------------------------------------------------------------------------------------
# layout
# --------------------------------------------------------------------------------------------

def asset(name: str) -> str:
    """assets/<name> with a content hash, so a changed stylesheet or script is never served stale."""
    import hashlib
    with open(os.path.join(ROOT, "assets", name), "rb") as handle:
        return f"assets/{name}?v={hashlib.md5(handle.read()).hexdigest()[:8]}"


def layout(slug: str, title: str, desc: str, body: str, wide: bool = False) -> str:
    current = ' aria-current="page"'
    counts = {"findings": len(findings_data.FINDINGS), "source": SOURCE_FILES, "docs": 9}
    nav = "".join(
        f'<a href="{s}.html"{current if s == slug else ""}>{label}'
        + (f' <span class="counter">{counts[s]}</span>' if s in counts else "") + "</a>"
        for s, label in PAGES)
    full_title = SITE_NAME if slug == "index" else f"{title} — {SITE_NAME}"
    return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="color-scheme" content="light dark">
<title>{html.escape(full_title)}</title>
<meta name="description" content="{html.escape(desc, quote=True)}">
<meta property="og:title" content="{html.escape(full_title, quote=True)}">
<meta property="og:description" content="{html.escape(desc, quote=True)}">
<link rel="icon" href="assets/favicon.svg" type="image/svg+xml">
<link rel="stylesheet" href="{asset("site.css")}">
<script>try{{var t=localStorage.getItem("tessera-theme");if(t)document.documentElement.setAttribute("data-theme",t)}}catch(e){{}}</script>
</head>
<body data-page="{slug}">
<header class="site"><div class="container">
<div class="titlebar">
<a class="brand" href="index.html">{brand_svg()}<span><span class="owner">EpicSkydex</span> <span class="slash">/</span> <strong>Tessera</strong></span></a>
<span class="Label wip">Work in progress</span>
<span class="spacer"></span>
<button class="theme-btn" id="theme" type="button" aria-label="Toggle light and dark theme" title="Toggle theme">◐</button>
</div>
<nav class="main" aria-label="Main">{nav}</nav>
</div></header>
<main><div class="container">
{NOTICE}
{body}
</div></main>
<footer class="site"><div class="container">
<div class="cols">
<div><h4>Tessera</h4><p>A regionised, multithreaded server engine for NeoForge 1.21.1 — by EpicSkydex. Work in progress, not fully playable yet; last engineering commit 2026-08-07.</p><p>Not an official Minecraft product. Not approved by or associated with Mojang or Microsoft, and not affiliated with NeoForged.</p></div>
<div><h4>Explore</h4><p>{"<br>".join(f'<a href="{s}.html">{label}</a>' for s, label in PAGES)}</p></div>
<div><h4>Take it with you</h4><p><a href="downloads/tessera-vs-neoforge-1.21.1.patch">Engine patch vs NeoForge 1.21.1</a> (code only)<br><a href="source.html">Browse every source file</a><br><a href="about.html#licence">Licence</a><br>Site assembled {BUILT}</p></div>
</div></div></footer>
<script src="{asset("site.js")}"></script>
{extra_scripts(slug)}
</body>
</html>
"""


def extra_scripts(slug: str) -> str:
    hl = '<script src="assets/vendor/highlight.bundle.min.js"></script>'
    if slug == "source":
        return f'{hl}\n<script src="{asset("source.js")}"></script>'
    if slug == "docs":
        return f'{hl}\n<script src="assets/vendor/marked.min.js"></script>\n<script src="{asset("docs.js")}"></script>'
    return ""


def render_fragment(path: str):
    text = open(path, encoding="utf-8").read()
    meta, _, body = text.partition("\n---\n")
    props = {}
    for line in meta.strip().splitlines():
        k, _, v = line.partition(":")
        props[k.strip()] = v.strip()
    manifest = json.load(open(os.path.join(ROOT, "assets", "manifest.json"), encoding="utf-8"))
    st = manifest["stats"]
    g = st["groups"]

    def lines(*names): return sum(g[n]["lines"] for n in names if n in g)

    stats = {
        "files": f"{st['files']:,}",
        "lines": f"{st['lines']:,}",
        "engine_lines": f"{lines('Engine — Tessera package'):,}",
        "engine_files": f"{g['Engine — Tessera package']['files']}",
        "test_lines": f"{lines('Engine — unit tests'):,}",
        "test_files": f"{g['Engine — unit tests']['files']}",
        "patch_lines": f"{lines('Engine — patches to Minecraft'):,}",
        "patch_files": f"{g['Engine — patches to Minecraft']['files']}",
        "mod_lines": f"{lines('Companion mod — Java', 'Companion mod — tests'):,}",
        "harness_lines": f"{lines('Engine — load-test harness'):,}",
        "doc_lines": f"{lines('Engine — documents'):,}",
        "engine_tree": f"{sum(len(f) for _, _, f in os.walk(os.path.join(ROOT, 'engine'))):,}",
        "commits_engine": str(sum(1 for _ in open(os.path.join(ROOT, "tools", "data", "fork_log.txt"), encoding="utf-8") if _.strip())),
        "commits_mod": str(sum(1 for _ in open(os.path.join(ROOT, "tools", "data", "companion_log.txt"), encoding="utf-8") if _.strip())),
        "code_lines": f"{lines('Engine — Tessera package', 'Engine — unit tests', 'Engine — patches to Minecraft', 'Companion mod — Java', 'Companion mod — tests', 'Engine — load-test harness'):,}",
    }

    def link(path: str, label: str) -> str:
        return f'<a href="source.html?f={path}"><code>{label}</code></a>'

    def sub(match):
        kind, _, key = match.group(1).partition(":")
        base = os.path.basename(key)
        label = base[:-5] if base.endswith(".java") else base
        if kind == "stat":
            return stats[key]
        if kind == "src":
            return link("engine/src/main/java/net/neoforged/neoforge/tessera/" + key, label)
        if kind == "csrc":
            return link("companion/src/main/java/com/epicskydex/server_engine_1_21_1_neoforge/" + key, label)
        if kind == "patch":
            return link("engine/patches/net/minecraft/" + key + ".patch", label + ".patch")
        if kind == "test":
            return link("engine/tests/src/junit/java/net/neoforged/neoforge/unittest/" + key, label)
        if kind == "file":
            return link(key, label)
        if kind == "finding":
            return f'<a href="findings.html#{key.lower()}">{key}</a>'
        if kind == "svg":
            return FIGURES[key]()
        if kind == "timeline":
            return timeline_html()
        if kind == "findings":
            return findings_html()
        raise KeyError(match.group(0))

    body = re.sub(r"\{\{([a-z]+(?::[A-Za-z0-9_./-]+)?)\}\}", sub, body)
    return props, body


def main() -> int:
    pages_dir = os.path.join(ROOT, "tools", "pages")
    for slug, _label in PAGES:
        frag = os.path.join(pages_dir, f"{slug}.html")
        props, body = render_fragment(frag)
        out = layout(slug, props.get("title", slug.title()), props.get("desc", ""), body)
        with open(os.path.join(ROOT, f"{slug}.html"), "w", encoding="utf-8", newline="\n") as handle:
            handle.write(out)
        print(f"wrote {slug}.html ({len(out):,} bytes)")
    with open(os.path.join(ROOT, "assets", "favicon.svg"), "w", encoding="utf-8") as handle:
        handle.write(
            '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 28 28">'
            '<rect width="28" height="28" rx="6" fill="#0e1217"/>'
            + "".join(
                f'<rect x="{(i % 3) * 8 + 3}" y="{(i // 3) * 8 + 3}" width="6.5" height="6.5" rx="1.4" fill="{c}"/>'
                for i, c in enumerate(["#4fd1c0", "#4fd1c0", "#f3b660", "#4fd1c0", "#a78bfa", "#f3b660", "#a78bfa", "#a78bfa", "#f3b660"]))
            + "</svg>")
    return 0


if __name__ == "__main__":
    sys.exit(main())
