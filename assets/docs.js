/* Document viewer: renders the project's Markdown handovers with marked + highlight.js. */
(function () {
  "use strict";

  var $ = function (id) { return document.getElementById(id); };
  var esc = function (s) { return s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;"); };

  var DOCS = [
    ["TESSERA", "Tessera — what it is", "The overview: the problem, the ownership approach, what is proven and what is not, the PoiManager defect, the barrier sleep."],
    ["ARCHITECTURE_HANDOVER", "Architecture handover", "Core mechanics, data safety, inbox protocol, the two deadlocks, bounded exceptions, instrumentation, the optimizer problem."],
    ["HANDOVER_PHASE_3", "Handover for Phase 3", "The long one (1 700 lines): every defect found after the rename, with measurements, in the order they happened. Sections 4a–4r."],
    ["COMPATIBILITY", "Writing mods for the engine", "Rules for mod authors. Older naming (ServerEngine)."],
    ["ASSIMILATION_01_NAVIGATIONS", "Assimilation 1 — active navigations", "Design of the first optimizer feature taken native, and why it closes an ownership hole."],
    ["ASSIMILATION_02_VMP", "Assimilation 2 — tracker index", "Design of the region-owned watcher index and the shadow comparison."],
    ["TESSERA_VPS_DEPLOYMENT", "VPS deployment and play-test", "How the Phase 3 play-test was meant to be run, scenario by scenario."],
    ["handover_context", "Handover context (Phase 5)", "Build discipline, the Lithium bypass, C2ME, the positive control. Older naming."],
    ["HANDOVER_SESSION_2026-08-06", "Session handover, 2026-08-06 (German)", "A note to the next chat session. In German; kept for the record."]
  ];
  var byKey = {};
  DOCS.forEach(function (d) { byKey[d[0]] = d; });

  var cache = {};

  function slug(text) {
    return text.toLowerCase().replace(/<[^>]+>/g, "").replace(/&[a-z]+;/g, "").replace(/[^a-z0-9À-ɏ]+/g, "-").replace(/^-+|-+$/g, "");
  }

  function renderList(active) {
    $("doclist").innerHTML = DOCS.map(function (d) {
      return '<li><a href="docs.html?d=' + d[0] + '" data-key="' + d[0] + '"' + (d[0] === active ? ' aria-current="true"' : "") +
        "><b>" + esc(d[1]) + "</b><span>" + esc(d[2]) + "</span></a></li>";
    }).join("");
  }

  function render(key, md) {
    var seen = {};
    var renderer = new marked.Renderer();
    renderer.heading = function (text, level, raw) {
      var plain = (raw || text).replace(/[*_`]/g, "");
      var m = /^(\d+[a-z]?)\.\s/.exec(plain);
      var id = m ? "sec-" + m[1].toLowerCase() : slug(plain) || "h";
      if (seen[id]) { seen[id]++; id += "-" + seen[id]; } else { seen[id] = 1; }
      return '<h' + level + ' id="' + id + '">' + text + '<a class="anchor" href="#' + id + '" aria-label="Link to this section">#</a></h' + level + ">\n";
    };
    renderer.link = function (href, title, text) {
      var h = href || "";
      if (/^(https?:|mailto:)/.test(h)) return '<a href="' + h + '" rel="noopener">' + text + "</a>";
      if (h.charAt(0) === "#") return '<a href="' + h + '">' + text + "</a>";
      var clean = h.replace(/^\.\//, "");
      var md = /^([A-Za-z0-9_\-.]+)\.md(#.*)?$/.exec(clean);
      if (md) {
        var anchor = md[2] || "";
        return byKey[md[1]] ? '<a href="docs.html?d=' + md[1] + anchor + '">' + text + "</a>" : "<span>" + text + "</span>";
      }
      return '<a href="source.html?f=' + encodeURI("engine/" + clean) + '">' + text + "</a>";
    };
    renderer.table = function (header, body) {
      return '<div class="tablewrap"><table><thead>' + header + "</thead><tbody>" + body + "</tbody></table></div>";
    };
    renderer.code = function (code, lang) {
      var l = (lang || "").split(/\s/)[0];
      var map = { sh: "bash", shell: "bash", console: "bash", bat: "dos", cmd: "dos", toml: "ini", patch: "diff" };
      l = map[l] || l;
      var html;
      try { html = l && hljs.getLanguage(l) ? hljs.highlight(code, { language: l, ignoreIllegals: true }).value : esc(code); }
      catch (e) { html = esc(code); }
      return "<pre><code class=\"hljs\">" + html + "</code></pre>";
    };
    return marked.parse(md, { renderer: renderer, gfm: true, breaks: false });
  }

  function show(key) {
    var d = byKey[key];
    if (!d) { $("doc").innerHTML = '<p class="muted">Choose a document on the left.</p>'; renderList(null); document.title = "Documents — Tessera"; return; }
    renderList(key);
    document.title = d[1] + " — Tessera documents";
    var done = function (md) {
      var body = render(key, md);
      var lang = key === "HANDOVER_SESSION_2026-08-06" ? '<div class="callout warn"><span class="title">German original</span>This note to the next session is in German. The findings it contains are summarised in English on the <a href="findings.html">Findings</a> page.</div>' : "";
      $("doc").innerHTML = '<p class="small muted" style="margin-top:0">Document: <code>engine/' + key + '.md</code> · <a href="source.html?f=engine/' + key + '.md">view raw source</a></p>' + lang + body;
      var target = location.hash && document.getElementById(decodeURIComponent(location.hash.slice(1)));
      if (target) target.scrollIntoView(); else window.scrollTo({ top: 0 });
    };
    if (cache[key]) { done(cache[key]); return; }
    $("doc").innerHTML = '<p class="muted">Loading…</p>';
    fetch("engine/" + key + ".md").then(function (r) { if (!r.ok) throw new Error(r.status); return r.text(); })
      .then(function (t) { cache[key] = t; done(t); })
      .catch(function (e) { $("doc").innerHTML = '<p>Could not load the document (' + esc(String(e.message || e)) + "). Serve the folder over HTTP — browsers block fetch() from file://.</p>"; });
  }

  function route() { show(new URLSearchParams(location.search).get("d")); }

  document.addEventListener("click", function (e) {
    var a = e.target.closest("a[href^='docs.html?d=']");
    if (!a || e.metaKey || e.ctrlKey || e.shiftKey) return;
    e.preventDefault();
    history.pushState(null, "", a.getAttribute("href"));
    route();
  });
  window.addEventListener("popstate", route);
  window.addEventListener("hashchange", function () {
    var t = document.getElementById(decodeURIComponent(location.hash.slice(1)));
    if (t) t.scrollIntoView();
  });

  if (typeof marked === "undefined") { $("doc").innerHTML = "<p>Markdown renderer failed to load.</p>"; return; }
  renderList(null);
  route();
})();
