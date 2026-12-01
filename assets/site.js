/* Shared behaviour: theme toggle, findings filter, region playground. No dependencies. */
(function () {
  "use strict";

  // ---- theme ------------------------------------------------------------------------------
  var root = document.documentElement;
  var btn = document.getElementById("theme");
  if (btn) {
    btn.addEventListener("click", function () {
      var current = root.getAttribute("data-theme");
      if (!current) current = matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
      var next = current === "dark" ? "light" : "dark";
      root.setAttribute("data-theme", next);
      try { localStorage.setItem("tessera-theme", next); } catch (e) { /* private mode */ }
    });
  }

  // ---- findings filter --------------------------------------------------------------------
  var chips = document.querySelectorAll(".chip[data-tag]");
  if (chips.length) {
    var articles = document.querySelectorAll("article.finding");
    var apply = function (tag) {
      chips.forEach(function (c) { c.setAttribute("aria-pressed", String(c.dataset.tag === tag)); });
      articles.forEach(function (a) {
        var tags = (a.dataset.tags || "").split(" ");
        a.hidden = !(tag === "all" || tags.indexOf(tag) !== -1);
      });
    };
    chips.forEach(function (c) { c.addEventListener("click", function () { apply(c.dataset.tag); }); });
    // A deep link (#f14) must show its target even if a filter would hide it.
    window.addEventListener("hashchange", function () {
      var el = document.getElementById(location.hash.slice(1));
      if (el && el.hidden) apply("all");
    });
  }

  // ---- region playground ------------------------------------------------------------------
  var gridEl = document.getElementById("pg-grid");
  if (gridEl) {
    var COLS = 18, ROWS = 9;
    var on = new Set();
    var key = function (x, y) { return y * COLS + x; };
    var cells = [];
    gridEl.style.gridTemplateColumns = "repeat(" + COLS + ", 1fr)";

    for (var y = 0; y < ROWS; y++) {
      for (var x = 0; x < COLS; x++) {
        var b = document.createElement("button");
        b.type = "button";
        b.className = "pg-cell";
        b.setAttribute("aria-label", "section " + x + "," + y);
        b.setAttribute("aria-pressed", "false");
        b.dataset.k = String(key(x, y));
        gridEl.appendChild(b);
        cells.push(b);
      }
    }

    // MERGE_RADIUS = 1: sections whose coordinates differ by at most one on both axes share a region.
    function components() {
      var seen = new Map(), n = 0, sizes = [];
      on.forEach(function (k0) {
        if (seen.has(k0)) return;
        var stack = [k0], size = 0;
        seen.set(k0, n);
        while (stack.length) {
          var k = stack.pop(); size++;
          var cx = k % COLS, cy = (k - cx) / COLS;
          for (var dy = -1; dy <= 1; dy++) for (var dx = -1; dx <= 1; dx++) {
            var nx = cx + dx, ny = cy + dy;
            if (nx < 0 || ny < 0 || nx >= COLS || ny >= ROWS) continue;
            var nk = key(nx, ny);
            if (on.has(nk) && !seen.has(nk)) { seen.set(nk, n); stack.push(nk); }
          }
        }
        sizes.push(size); n++;
      });
      return { seen: seen, count: n, sizes: sizes };
    }

    function render() {
      var c = components();
      cells.forEach(function (el) {
        var k = Number(el.dataset.k);
        var lit = on.has(k);
        el.setAttribute("aria-pressed", String(lit));
        el.style.background = lit ? "var(--r" + (c.seen.get(k) % 8) + ")" : "";
      });
      document.getElementById("pg-sections").textContent = on.size;
      document.getElementById("pg-regions").textContent = c.count;
      document.getElementById("pg-largest").textContent = c.sizes.length ? Math.max.apply(null, c.sizes) : 0;
      var v = document.getElementById("pg-verdict");
      v.textContent = c.count >= 2 ? "yes, " + c.count + " at once" : (c.count === 1 ? "no — one region" : "—");
    }

    gridEl.addEventListener("click", function (e) {
      var t = e.target.closest(".pg-cell");
      if (!t) return;
      var k = Number(t.dataset.k);
      if (on.has(k)) on.delete(k); else on.add(k);
      render();
    });

    function block(x0, y0, w, h) {
      for (var yy = y0; yy < y0 + h; yy++) for (var xx = x0; xx < x0 + w; xx++) on.add(key(xx, yy));
    }
    var presets = {
      clear: function () {},
      player: function () { block(7, 3, 3, 3); },
      two: function () { block(2, 2, 3, 3); block(12, 5, 3, 3); },
      factory: function () { block(1, 4, 16, 1); block(5, 3, 2, 3); block(11, 3, 3, 2); },
      gap: function () { block(3, 3, 3, 3); block(7, 3, 3, 3); }
    };
    document.querySelectorAll("[data-preset]").forEach(function (b) {
      b.addEventListener("click", function () {
        on.clear();
        presets[b.dataset.preset]();
        render();
      });
    });
    presets.two(); render();
  }
})();
