# Tessera

**A region-based, multithreaded tick for NeoForge 1.21.1 servers** — Folia-inspired ownership instead of
locking, built into NeoForge so ordinary mods keep working.

> **Work in progress — not fully playable yet.** It already boots and runs a 451-mod pack and ticks regions
> in parallel in tests, but it has not been proven in long sessions with many real players or on Linux, so
> it is not ready for a production server. The numbers here come from the project's own logs and were not
> independently audited.

This repository is everything: the complete engine, the companion mod, the findings, the measurements and
the documentation site. **Download it, build it, and keep going.**

## Quick start

```sh
git clone https://github.com/EpicSkydex/Tessera-A-Multithreaded-NeoForge-Engine.git
cd Tessera-A-Multithreaded-NeoForge-Engine/engine
# JDK 21 (the Gradle 8.13 wrapper does not run on JDK 25)
./gradlew setup
./gradlew :neoforge:installerJar
```

These steps come from the project's handovers and were not re-run when this repository was assembled
(2026-12-01). Details, flags and the `/tessera` commands: **[Build & run](build.html)** (or `tools/pages/build.html`). The
project's open work, in priority order, is on the **About** page.

## What is in here

| Folder | Contents |
|---|---|
| `engine/` | The complete engine — the NeoForge 1.21.1 fork with Tessera, builds with `./gradlew`. Fork `fc6d2c43c`, upstream base `neoforged/NeoForge` `127d502d9`. |
| `companion/` | The companion mod: `/tessera` commands, optimizer guard, bytecode verifier, C2ME shims (`87f26e2`). |
| `legacy/asyncengine/` | The abandoned predecessor, kept for reference. |
| `deploy/` | Launch script and config examples from the Phase 3 release package. |
| `downloads/` | The engine's changes as one patch against NeoForge `127d502d9`. |
| `*.html`, `assets/`, `tools/` | The documentation site (below). |

## The documentation site

`index.html` and friends are a static site: overview, architecture (with an interactive partition), 25
findings, measurements, mod compatibility, a timeline, a source browser and the original handover documents.
Open it through any static web server (browsers block `fetch()` from `file://`):

```sh
python -m http.server 8765      # then http://localhost:8765/
```

To publish with GitHub Pages: **Settings → Pages → Deploy from a branch → `main` / `(root)`**. All links
are relative. Regenerate after editing `tools/` (Python 3, standard library only):

```sh
python tools/make_manifest.py
python tools/build_site.py
```

## Licence

**GNU Lesser General Public License v2.1** (`LICENSE`) — NeoForge's licence, of which the engine is a
derivative; it covers everything in this repository. `assets/vendor/` keeps its own licences (highlight.js
BSD-3-Clause, marked MIT). The patches contain surrounding lines of Minecraft code, as NeoForge's own
repository does; see the Minecraft EULA. Not an official Minecraft product; not approved by or associated
with Mojang or Microsoft; not affiliated with NeoForged.
