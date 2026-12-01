"""Write assets/manifest.json: the index behind the source browser.

The manifest drives the source browser (tree, line counts, one-line notes) and the numbers on the
home page, so those numbers are counted, not typed.  Python 3 standard library only.

    python tools/make_manifest.py
"""

from __future__ import annotations

import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = ROOT
OUT = os.path.join(ROOT, "assets", "manifest.json")

LANG = {
    ".java": "java", ".py": "python", ".sh": "bash", ".bat": "dos", ".json": "json",
    ".md": "markdown", ".patch": "diff", ".gradle": "groovy", ".properties": "properties",
    ".toml": "ini", ".cfg": "ini", ".xml": "xml", ".yml": "yaml", ".yaml": "yaml",
    ".txt": "plaintext", ".gitignore": "plaintext", ".gitattributes": "plaintext",
}


def classify(path: str) -> str:
    """Group a file by what it is, so the tree and the totals read sensibly."""
    p = path
    if p.startswith("legacy/"):
        return "Legacy — Asyncengine (abandoned predecessor)"
    if p.startswith("deploy/"):
        return "Deploy — launch and config examples"
    if p.startswith("companion/"):
        if "/src/test/" in p:
            return "Companion mod — tests"
        if "/src/main/java/" in p:
            return "Companion mod — Java"
        return "Companion mod — build and resources"
    if p.startswith("engine/patches/"):
        return "Engine — patches to Minecraft"
    if p.startswith("engine/src/main/java/net/neoforged/neoforge/tessera/"):
        return "Engine — Tessera package"
    if p.startswith("engine/tests/"):
        return "Engine — unit tests"
    if p.startswith("engine/scratchpad/"):
        return "Engine — load-test harness"
    if p.startswith("engine/") and p.endswith(".md"):
        return "Engine — documents"
    if p.startswith("engine/src/"):
        return "Engine — other NeoForge changes"
    return "Engine — scripts and misc"


def first_sentence(text: str) -> str:
    """First sentence of the first Javadoc block in a Java file, or ''."""
    # Skip the licence header comment (it is a plain /* */ block); take the first /** */.
    m = re.search(r"/\*\*(.*?)\*/", text, re.S)
    if not m:
        return ""
    body = m.group(1)
    body = re.sub(r"^\s*\* ?", "", body, flags=re.M)
    body = re.sub(r"<h\d>.*?</h\d>", " ", body, flags=re.S)
    body = re.sub(r"\{@(?:code|link|linkplain)\s+([^}]*)\}", r"\1", body)
    body = re.sub(r"</?[a-zA-Z][^>]*>", " ", body)
    body = re.sub(r"@\w+.*", "", body, flags=re.S)
    body = re.sub(r"\s+", " ", body).strip()
    body = re.sub(r"\s+([.,;:])", r"\1", body)
    if not body:
        return ""
    cut = re.search(r"(?<=[.!?])\s", body)
    sentence = body[: cut.start()] if cut else body
    if len(sentence) > 230:
        sentence = sentence[:227].rstrip() + "…"
    return sentence


def python_doc(text: str) -> str:
    m = re.match(r'\s*(?:#!.*\n)?\s*(?:"""|\'\'\')(.*?)(?:"""|\'\'\')', text, re.S)
    if not m:
        return ""
    body = re.sub(r"\s+", " ", m.group(1)).strip()
    cut = re.search(r"(?<=[.!?])\s", body)
    sentence = body[: cut.start()] if cut else body
    return sentence[:227] + "…" if len(sentence) > 230 else sentence


def selected_paths() -> list[str]:
    """What the source browser lists: everything Tessera changed or added in the engine fork (the full
    NeoForge tree is in engine/ and is not repeated here), plus the whole of the other folders."""
    paths: list[str] = []
    listing = os.path.join(ROOT, "tools", "data", "engine_files.txt")
    with open(listing, encoding="utf-8") as handle:
        paths += ["engine/" + line.strip() for line in handle if line.strip()]
    for top in ("companion", "legacy", "deploy"):
        for dirpath, dirnames, filenames in os.walk(os.path.join(ROOT, top)):
            dirnames[:] = sorted(d for d in dirnames if d not in ("build", ".gradle", ".git"))
            for name in sorted(filenames):
                paths.append(os.path.relpath(os.path.join(dirpath, name), ROOT).replace(os.sep, "/"))
    return paths


def build() -> dict:
    files = []
    for rel in selected_paths():
        full = os.path.join(ROOT, rel)
        name = os.path.basename(rel)
        ext = os.path.splitext(name)[1].lower() or name
        with open(full, "rb") as handle:
            raw = handle.read()
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError:
            continue  # binary: not part of the browsable source
        lines = text.count("\n") + (0 if text.endswith("\n") or not text else 1)
        note = ""
        if name.endswith(".java"):
            note = first_sentence(text)
        elif name.endswith(".py"):
            note = python_doc(text)
        files.append({
            "p": rel,
            "s": len(raw),
            "l": lines,
            "g": classify(rel),
            "x": LANG.get(ext, "plaintext"),
            **({"n": note} if note else {}),
        })

    groups: dict[str, dict] = {}
    for f in files:
        g = groups.setdefault(f["g"], {"files": 0, "lines": 0, "bytes": 0})
        g["files"] += 1
        g["lines"] += f["l"]
        g["bytes"] += f["s"]

    stats = {
        "files": len(files),
        "lines": sum(f["l"] for f in files),
        "bytes": sum(f["s"] for f in files),
        "groups": groups,
    }
    return {"stats": stats, "files": files}


def main() -> int:
    manifest = build()
    out = OUT
    with open(out, "w", encoding="utf-8") as handle:
        json.dump(manifest, handle, ensure_ascii=False, separators=(",", ":"))
    s = manifest["stats"]
    print(f"{s['files']} files, {s['lines']:,} lines, {s['bytes']:,} bytes -> {os.path.relpath(out, ROOT)}")
    for name, g in sorted(s["groups"].items()):
        print(f"  {name:<40} {g['files']:>4} files {g['lines']:>8,} lines")
    return 0


if __name__ == "__main__":
    sys.exit(main())
