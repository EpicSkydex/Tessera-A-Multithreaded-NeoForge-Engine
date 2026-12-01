/* Source browser: tree, syntax-highlighted file view with line anchors, content search. */
(function () {
  "use strict";

  var $ = function (id) { return document.getElementById(id); };
  var esc = function (s) { return s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;"); };
  var BASE = "";

  var ICON_DIR = '<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><path d="M1.75 2.5A1.75 1.75 0 0 0 0 4.25v8C0 13.216.784 14 1.75 14h12.5A1.75 1.75 0 0 0 16 12.25v-6.5A1.75 1.75 0 0 0 14.25 4H7.5L6.2 2.7a.75.75 0 0 0-.53-.2z"/></svg>';
  var ICON_FILE = '<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><path d="M3.5 1.5h6L13 5v9a.5.5 0 0 1-.5.5h-9a.5.5 0 0 1-.5-.5v-12a.5.5 0 0 1 .5-.5z"/></svg>';

  var manifest = null, byPath = {}, texts = {}, current = null;

  var FIRST = [
    "engine/src/main/java/net/neoforged/neoforge/tessera/Tessera.java",
    "engine/src/main/java/net/neoforged/neoforge/tessera/region/ThreadedRegionizer.java",
    "engine/src/main/java/net/neoforged/neoforge/tessera/tick/RegionTickLoop.java",
    "engine/src/main/java/net/neoforged/neoforge/tessera/tick/RegionTickScheduler.java",
    "engine/src/main/java/net/neoforged/neoforge/tessera/tracking/TrackerShadow.java",
    "engine/src/main/java/net/neoforged/neoforge/tessera/transfer/EntityTransfer.java",
    "engine/patches/net/minecraft/world/level/Level.java.patch",
    "engine/tests/src/junit/java/net/neoforged/neoforge/unittest/SplitMigrationCorridorTest.java",
    "companion/src/main/java/com/epicskydex/server_engine_1_21_1_neoforge/guard/CallSiteVerifier.java",
    "engine/scratchpad/soak.py"
  ];

  // ---------------------------------------------------------------- helpers
  function fmtBytes(n) { return n < 1024 ? n + " B" : (n / 1024).toFixed(n < 10240 ? 1 : 0) + " KB"; }

  function link(path, extra) {
    return "source.html?f=" + encodeURI(path) + (extra || "");
  }

  /** Highlight `text`, then split into lines without breaking spans that cross a newline. */
  function highlightLines(text, lang) {
    var html;
    if (lang && lang !== "plaintext" && window.hljs && hljs.getLanguage(lang)) {
      try { html = hljs.highlight(text, { language: lang, ignoreIllegals: true }).value; }
      catch (e) { html = esc(text); }
    } else {
      html = esc(text);
    }
    var out = [], open = [], line = "", i = 0, re = /<span[^>]*>|<\/span>|\n/g, m, last = 0;
    while ((m = re.exec(html))) {
      line += html.slice(last, m.index);
      last = m.index + m[0].length;
      if (m[0] === "\n") {
        out.push(line + "</span>".repeat(open.length));
        line = open.join("");
      } else if (m[0] === "</span>") {
        open.pop(); line += m[0];
      } else {
        open.push(m[0]); line += m[0];
      }
    }
    line += html.slice(last);
    if (line.replace(/<[^>]*>/g, "") !== "" || out.length === 0) out.push(line + "</span>".repeat(open.length));
    return out;
  }

  // ---------------------------------------------------------------- tree
  function buildTree(files) {
    var root = { dirs: {}, files: [], name: "" };
    files.forEach(function (f) {
      var parts = f.p.split("/"), node = root;
      for (var i = 0; i < parts.length - 1; i++) {
        node = node.dirs[parts[i]] || (node.dirs[parts[i]] = { dirs: {}, files: [], name: parts[i] });
      }
      node.files.push(f);
    });
    return root;
  }

  function countFiles(node) {
    var n = node.files.length;
    Object.keys(node.dirs).forEach(function (k) { n += countFiles(node.dirs[k]); });
    return n;
  }

  function renderNode(node, filter, activePath, depth) {
    var html = "";
    Object.keys(node.dirs).sort().forEach(function (name) {
      var d = node.dirs[name], label = name;
      // Compress chains of single-child directories: net/neoforged/neoforge/tessera
      while (Object.keys(d.dirs).length === 1 && d.files.length === 0) {
        var only = Object.keys(d.dirs)[0];
        label += "/" + only; d = d.dirs[only];
      }
      var inner = renderNode(d, filter, activePath, depth + 1);
      if (!inner) return;
      var holdsActive = activePath && inner.indexOf('aria-current="true"') !== -1;
      var open = filter || holdsActive || depth < 1;
      html += '<li class="dir' + (open ? " open" : "") + '"><button type="button">' + ICON_DIR + esc(label) +
        '<span class="n">' + countFiles(d) + '</span></button><ul>' + inner + "</ul></li>";
    });
    node.files.slice().sort(function (a, b) { return a.p.localeCompare(b.p); }).forEach(function (f) {
      var base = f.p.slice(f.p.lastIndexOf("/") + 1);
      if (filter && f.p.toLowerCase().indexOf(filter) === -1) return;
      var cur = f.p === activePath ? ' aria-current="true"' : "";
      html += '<li><a class="file" href="' + link(f.p) + '" data-path="' + esc(f.p) + '"' + cur +
        (f.n ? ' title="' + esc(f.n) + '"' : "") + ">" + ICON_FILE + esc(base) + "</a></li>";
    });
    return html;
  }

  function drawTree() {
    var filter = $("filter").value.trim().toLowerCase();
    var tree = buildTree(manifest.files);
    var html = renderNode(tree, filter, current, 0);
    $("tree").innerHTML = html || '<li class="muted small">No file matches.</li>';
    var a = $("tree").querySelector('[aria-current="true"]');
    if (a && !filter) a.scrollIntoView({ block: "nearest" });
  }

  // ---------------------------------------------------------------- welcome
  function drawWelcome() {
    var g = manifest.stats.groups, rows = "";
    Object.keys(g).sort().forEach(function (k) {
      rows += "<tr><td>" + esc(k) + '</td><td class="num">' + g[k].files + '</td><td class="num">' + g[k].lines.toLocaleString("en") + "</td></tr>";
    });
    rows += '<tr><td><strong>Total</strong></td><td class="num"><strong>' + manifest.stats.files + '</strong></td><td class="num"><strong>' +
      manifest.stats.lines.toLocaleString("en") + "</strong></td></tr>";
    $("groups").querySelector("tbody").innerHTML = rows;
    $("firstfiles").innerHTML = FIRST.filter(function (p) { return byPath[p]; }).map(function (p) {
      var f = byPath[p];
      return '<li><a href="' + link(p) + '" data-path="' + esc(p) + '"><code>' + esc(p.slice(p.lastIndexOf("/") + 1)) + "</code></a> <span class=\"muted small\">" +
        f.l + " lines" + (f.n ? " — " + esc(f.n) : "") + "</span></li>";
    }).join("");
  }

  // ---------------------------------------------------------------- file view
  function parseHash() {
    var m = /^#L(\d+)(?:-L?(\d+))?$/.exec(location.hash);
    if (!m) return null;
    var a = +m[1], b = m[2] ? +m[2] : a;
    return { a: Math.min(a, b), b: Math.max(a, b) };
  }

  function applyHash(scroll) {
    var range = parseHash();
    document.querySelectorAll("#code tr.hit").forEach(function (r) { r.classList.remove("hit"); });
    if (!range) return;
    var first = null;
    for (var n = range.a; n <= range.b; n++) {
      var row = document.getElementById("L" + n);
      if (row) { row.classList.add("hit"); if (!first) first = row; }
    }
    if (first && scroll) first.scrollIntoView({ block: "center" });
  }

  function showFile(path, pushed) {
    var f = byPath[path];
    $("welcome").hidden = true;
    $("fileview").hidden = false;
    current = path;
    drawTree();
    if (!f) {
      $("fpath").textContent = path;
      $("fmeta").textContent = "";
      $("code").innerHTML = '<p style="padding:1rem">No such file in the source archive.</p>';
      return;
    }
    $("fpath").textContent = path;
    $("fmeta").textContent = f.l.toLocaleString("en") + " lines · " + fmtBytes(f.s) + " · " + f.x;
    $("fraw").href = BASE + path;
    var note = $("fnote");
    note.innerHTML = f.n ? "<strong>About this file:</strong> " + esc(f.n) : "";
    if (/^engine\/[A-Za-z0-9_\-]+\.md$/.test(path)) {
      var key = path.replace(/^engine\//, "").replace(/\.md$/, "");
      note.innerHTML += (note.innerHTML ? " · " : "") + '<a href="docs.html?d=' + encodeURIComponent(key) + '">Read it rendered →</a>';
    }
    document.title = path.slice(path.lastIndexOf("/") + 1) + " — Tessera source";
    $("code").innerHTML = '<p style="padding:1rem" class="muted">Loading…</p>';
    var show = function (text) {
      var lines = highlightLines(text, f.x), rows = [];
      for (var i = 0; i < lines.length; i++) {
        var n = i + 1;
        rows.push('<tr id="L' + n + '"><td class="ln"><a href="#L' + n + '">' + n + '</a></td><td class="code">' + (lines[i] || " ") + "</td></tr>");
      }
      $("code").innerHTML = "<table><tbody>" + rows.join("") + "</tbody></table>";
      $("code").scrollTop = 0;
      applyHash(true);
    };
    if (texts[path] != null) { show(texts[path]); return; }
    fetch(BASE + path).then(function (r) {
      if (!r.ok) throw new Error(r.status);
      return r.text();
    }).then(function (t) { texts[path] = t; if (current === path) show(t); })
      .catch(function (e) { $("code").innerHTML = '<p style="padding:1rem">Could not load the file (' + esc(String(e.message || e)) + ").</p>"; });
  }

  function showWelcome() {
    current = null;
    $("welcome").hidden = false;
    $("fileview").hidden = true;
    document.title = "Source — Tessera";
    drawTree();
  }

  function route() {
    var f = new URLSearchParams(location.search).get("f");
    if (f) showFile(f); else showWelcome();
  }

  function navigate(path) {
    history.pushState(null, "", link(path));
    route();
    window.scrollTo({ top: 0 });
  }

  // ---------------------------------------------------------------- search
  var loadingAll = null;
  function loadAll(progress) {
    if (loadingAll) return loadingAll;
    var paths = manifest.files.map(function (f) { return f.p; }).filter(function (p) { return texts[p] == null; });
    var done = 0, idx = 0;
    loadingAll = new Promise(function (resolve) {
      function next() {
        if (idx >= paths.length) { if (done >= paths.length) resolve(); return; }
        var p = paths[idx++];
        fetch(BASE + p).then(function (r) { return r.ok ? r.text() : ""; }).catch(function () { return ""; })
          .then(function (t) { texts[p] = t; done++; progress(done, paths.length); if (done >= paths.length) resolve(); else next(); });
      }
      if (!paths.length) resolve();
      for (var i = 0; i < 8; i++) next();
    });
    return loadingAll;
  }

  function search(q) {
    var box = $("results");
    box.hidden = false;
    box.innerHTML = '<p class="muted">Loading source for search… <span id="prog"></span></p>';
    loadAll(function (d, n) { var s = $("prog"); if (s) s.textContent = d + " / " + n; }).then(function () {
      var needle = q.toLowerCase(), hits = [], total = 0, files = 0;
      manifest.files.forEach(function (f) {
        var t = texts[f.p]; if (!t) return;
        var lines = t.split("\n"), got = false;
        for (var i = 0; i < lines.length; i++) {
          if (lines[i].toLowerCase().indexOf(needle) !== -1) {
            total++; got = true;
            if (hits.length < 300) hits.push({ p: f.p, n: i + 1, text: lines[i] });
          }
        }
        if (got) files++;
      });
      if (!total) { box.innerHTML = "<p>No matches for <code>" + esc(q) + "</code>.</p>"; return; }
      var re = new RegExp(q.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"), "ig");
      var html = "<p><strong>" + total.toLocaleString("en") + "</strong> matches in " + files + " files" + (total > hits.length ? " (showing the first " + hits.length + ")" : "") + ":</p><ul>";
      hits.forEach(function (h) {
        var t = h.text.trim(); if (t.length > 200) t = t.slice(0, 200) + "…";
        html += "<li><a class=\"loc\" href=\"" + link(h.p, "#L" + h.n) + "\" data-path=\"" + esc(h.p) + "\" data-line=\"" + h.n + "\">" + esc(h.p.replace(/^.*\//, "")) + ":" + h.n + "</a> <span class=\"muted small\">" + esc(h.p.replace(/\/[^/]*$/, "")) + "</span><br><code>" + esc(t).replace(re, function (m) { return "<mark>" + m + "</mark>"; }) + "</code></li>";
      });
      box.innerHTML = html + "</ul>";
    });
  }

  // ---------------------------------------------------------------- wiring
  fetch("assets/manifest.json").then(function (r) { return r.json(); }).then(function (m) {
    manifest = m;
    m.files.forEach(function (f) { byPath[f.p] = f; });
    drawWelcome();
    route();

    $("filter").addEventListener("input", drawTree);
    $("tree").addEventListener("click", function (e) {
      var dirBtn = e.target.closest(".dir > button");
      if (dirBtn) { dirBtn.parentNode.classList.toggle("open"); return; }
      var a = e.target.closest("a.file");
      if (a && !e.metaKey && !e.ctrlKey && !e.shiftKey) { e.preventDefault(); navigate(a.dataset.path); }
    });
    document.addEventListener("click", function (e) {
      var a = e.target.closest("#firstfiles a, #results a.loc");
      if (a && !e.metaKey && !e.ctrlKey && !e.shiftKey) {
        e.preventDefault();
        var line = a.dataset.line;
        history.pushState(null, "", link(a.dataset.path, line ? "#L" + line : ""));
        route();
        window.scrollTo({ top: 0 });
      }
    });
    $("grep").addEventListener("submit", function (e) {
      e.preventDefault();
      var q = $("q").value.trim();
      if (q.length >= 2) search(q);
    });
    $("code").addEventListener("click", function (e) {
      var a = e.target.closest("td.ln a");
      if (!a) return;
      e.preventDefault();
      var n = a.textContent, sel = parseHash();
      if (e.shiftKey && sel) history.replaceState(null, "", "#L" + Math.min(sel.a, +n) + "-L" + Math.max(sel.b, +n));
      else history.replaceState(null, "", "#L" + n);
      applyHash(false);
    });
    $("fcopy").addEventListener("click", function () {
      var b = $("fcopy");
      var done = function () { b.textContent = "Copied"; setTimeout(function () { b.textContent = "Copy link to line"; }, 1400); };
      if (navigator.clipboard) navigator.clipboard.writeText(location.href).then(done, function () { window.prompt("Copy this link:", location.href); });
      else window.prompt("Copy this link:", location.href);
    });
    window.addEventListener("popstate", route);
    window.addEventListener("hashchange", function () { applyHash(true); });
  }).catch(function () {
    $("tree").innerHTML = '<li class="muted small">Could not load assets/manifest.json. Serve the folder over HTTP (for example <code>python -m http.server</code>) — browsers block fetch() from file://.</li>';
  });
})();
