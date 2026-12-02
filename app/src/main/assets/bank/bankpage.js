// Runs inside a bank's web page in the "Auto update" screen (BankSyncActivity).
// General rules only, no per-bank scripts: find the login boxes, fill them, find money
// amounts, and remember (on this phone only) which amount is the balance once you tap it.
// Java calls window.__ledgerBank.scan / fill / teach and reads the JSON it returns.
// Nothing here talks to the network or to Ledger; it only reads and fills this page.
(function () {
  if (window.__ledgerBank && window.__ledgerBank.v === 3) return;

  var MARK = "data-ledger-teach";

  // ---------- walking the page (including open shadow roots) ----------
  function allEls(root, out) {
    out = out || [];
    var list = root.querySelectorAll("*");
    for (var i = 0; i < list.length; i++) {
      out.push(list[i]);
      if (list[i].shadowRoot) allEls(list[i].shadowRoot, out);
    }
    return out;
  }
  function parentOf(el) {
    if (el.parentElement) return el.parentElement;
    var r = el.getRootNode && el.getRootNode();
    return r && r.host ? r.host : null;
  }
  function contains(a, b) { // a is an ancestor of b, crossing shadow roots
    for (var p = parentOf(b); p; p = parentOf(p)) if (p === a) return true;
    return false;
  }
  var testVisible = null; // tests on a page with no layout set this
  function visible(el) {
    if (testVisible) return testVisible(el);
    if (!el.getClientRects || !el.getClientRects().length) return false;
    var cs = window.getComputedStyle(el);
    if (cs.visibility === "hidden" || cs.display === "none" || Number(cs.opacity) === 0) return false;
    var r = el.getBoundingClientRect();
    return r.width > 1 && r.height > 1;
  }
  function squash(t) { return String(t || "").replace(/[\s ​]+/g, " ").trim(); }

  // ---------- money ----------
  var SKIP_TAGS = { SCRIPT: 1, STYLE: 1, NOSCRIPT: 1, OPTION: 1, SELECT: 1, TEXTAREA: 1, INPUT: 1, TEMPLATE: 1, SVG: 1, TITLE: 1, HEAD: 1 };
  // "$1,234.56", "-$12.00", "($12.00)", "1,234.56 CR", "USD 99.10", "$ 1 234"? (no, US formats only)
  var MONEY_RE = /^([(\-−])?(USD|US\$|\$)?([\-−])?(\d{1,3}(?:,\d{3})+|\d+)(\.\d{1,2})?\)?(CR|DR)?$/i;
  function money(text) {
    var t = String(text || "").replace(/[\s ​]+/g, "");
    if (!t || t.length > 24) return null;
    var m = MONEY_RE.exec(t);
    if (!m) return null;
    var hasSign = !!m[2], cents = m[5];
    if (!hasSign && !(cents && cents.length === 3)) return null; // a bare "1234" is an account number, not money
    var v = Number(m[4].replace(/,/g, "") + (cents || ""));
    if (!isFinite(v)) return null;
    var neg = !!(m[1] || m[3]);
    return { v: neg ? -v : v, digits: (m[4] + (cents || "")).replace(/\D/g, "").length };
  }
  var MONEY_IN_TEXT = /[(\-−]?\s?(?:USD|US\$|\$)\s?[\-−]?\s?\d[\d,]*(?:\.\d{1,2})?\)?|[(\-−]?\d[\d,]*\.\d{2}\)?(?:\s?(?:CR|DR))?/gi;
  var DATE_IN_TEXT = /\b\d{1,2}[\/.\-]\d{1,2}(?:[\/.\-]\d{2,4})?\b|\b\d{1,2}:\d{2}(?::\d{2})?\s?(?:am|pm)?\b|\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\.?\s+\d{1,2}(?:,?\s+\d{4})?\b/gi;
  function clean(t) {
    return squash(String(t || "").replace(MONEY_IN_TEXT, " ").replace(DATE_IN_TEXT, " ")).toLowerCase().slice(0, 160);
  }

  // Every visible money amount on the page, smallest element that holds each one.
  function amounts() {
    var els = allEls(document), c = [];
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      if (SKIP_TAGS[el.tagName && el.tagName.toUpperCase()]) continue;
      if (el.closest && el.closest("[" + MARK + "-ui]")) continue;
      var txt = el.textContent;
      if (!txt || txt.length > 60) continue;
      var m = money(txt);
      if (!m) continue;
      if (!visible(el)) continue;
      c.push({ el: el, v: m.v, digits: m.digits, text: squash(txt) });
    }
    // parent and child both read as money ("$1,234" + ".56"): keep whichever holds more digits
    var keep = [];
    for (var a = 0; a < c.length; a++) {
      var drop = false;
      for (var b = 0; b < c.length && !drop; b++) {
        if (a === b) continue;
        if (contains(c[a].el, c[b].el) && c[b].digits >= c[a].digits) drop = true;      // a is the wrapper
        else if (contains(c[b].el, c[a].el) && c[b].digits > c[a].digits) drop = true;  // a is a fragment
      }
      if (!drop) keep.push(c[a]);
    }
    return keep;
  }

  // ---------- describing one amount so it can be found again ----------
  function stableToken(s) {
    return /^[A-Za-z][\w\-]{1,40}$/.test(s) && !/\d{3,}/.test(s) &&
      !/^(css|sc|jsx|svelte|emotion|ng-|_ng|mat-mdc|ember|chakra|mui|Mui|tw-)/.test(s) &&
      !/[A-Za-z]{2,}-[A-Za-z0-9]{5,}$/.test(s) || /^(balance|amount|available|current)/i.test(s);
  }
  function pathOf(el) {
    var segs = [];
    for (var e = el; e && e.nodeType === 1 && segs.length < 12; e = parentOf(e)) {
      var tag = e.tagName.toLowerCase();
      if (tag === "body" || tag === "html") break;
      if (e.id && stableToken(e.id)) { segs.unshift(tag + "#" + e.id); break; }
      var cls = [];
      var cl = e.classList || [];
      for (var i = 0; i < cl.length && cls.length < 2; i++) if (stableToken(cl[i])) cls.push(cl[i]);
      var n = 1, p = e.parentNode;
      if (p && p.children) for (var j = 0; j < p.children.length && p.children[j] !== e; j++) if (p.children[j].tagName === e.tagName) n++;
      segs.unshift(tag + (cls.length ? "." + cls.join(".") : "") + ":" + n);
    }
    return segs.join(">");
  }
  // the label row around an amount: nearest ancestor that has some words in it
  function ctxOf(el) {
    var p = el;
    for (var k = 0; k < 6; k++) {
      p = parentOf(p);
      if (!p || p === document.body) break;
      var t = clean(p.textContent);
      if (/[a-z]{3,}/.test(t)) return t;
    }
    return "";
  }
  // the whole row an amount sits in (account name and all), as far up as stays short
  function rowOf(el) {
    var p = el, best = "";
    for (var k = 0; k < 8; k++) {
      p = parentOf(p);
      if (!p || p === document.body) break;
      var t = clean(p.textContent);
      if (t.length > 140) break;
      if (/[a-z]{3,}/.test(t)) best = t;
    }
    return best;
  }
  function textNodes(root) {
    var out = [], w = document.createTreeWalker(root, 4 /* NodeFilter.SHOW_TEXT */, null), n;
    while ((n = w.nextNode())) if (/[A-Za-z]{2,}/.test(n.nodeValue)) out.push(n);
    return out;
  }
  // words just before and just after the amount (e.g. "Available" / "Current balance")
  function labelsOf(el) {
    var root = el;
    for (var k = 0; k < 4 && parentOf(root) && parentOf(root) !== document.body; k++) root = parentOf(root);
    var nodes = textNodes(root), prev = "", next = "";
    for (var i = 0; i < nodes.length; i++) {
      var pos = el.compareDocumentPosition(nodes[i]);
      if (el.contains(nodes[i])) continue;
      if (pos & 2) prev = nodes[i].nodeValue; // preceding: keep the last one
      else if ((pos & 4) && !next) next = nodes[i].nodeValue;
    }
    return { prev: clean(prev).slice(0, 50), next: clean(next).slice(0, 50) };
  }
  function describe(c, list) {
    var l = labelsOf(c.el);
    return { path: pathOf(c.el), ctx: ctxOf(c.el), row: rowOf(c.el), prev: l.prev, next: l.next, idx: list.indexOf(c), n: list.length };
  }
  function words(s) { return String(s || "").split(/[^a-z0-9]+/).filter(function (w) { return w.length > 1; }); }
  function overlap(a, b) {
    var A = words(a), B = words(b);
    if (!A.length || !B.length) return 0;
    var set = {}, hit = 0;
    B.forEach(function (w) { set[w] = 1; });
    A.forEach(function (w) { if (set[w]) hit++; });
    return hit / Math.max(A.length, B.length);
  }
  function score(d, a) {
    var s = 0;
    if (d.path && d.path === a.path) s += 3;
    if (a.ctx) { if (d.ctx === a.ctx) s += 3; else if (overlap(d.ctx, a.ctx) >= 0.7) s += 2; }
    if (a.row && a.row !== a.ctx) { if (d.row === a.row) s += 5; else if (overlap(d.row, a.row) >= 0.75) s += 3; }
    if (a.prev && d.prev === a.prev) s += 2;
    if (a.next && d.next === a.next) s += 1;
    if (d.idx === a.idx && d.n === a.n) s += 1;
    return s;
  }
  function findBalance(anchor) {
    var list = amounts();
    if (!anchor || !list.length) return { count: list.length };
    var best = null, second = -1;
    for (var i = 0; i < list.length; i++) {
      var s = score(describe(list[i], list), anchor);
      if (!best || s > best.s) { if (best) second = Math.max(second, best.s); best = { c: list[i], s: s }; }
      else second = Math.max(second, s);
    }
    if (best.s < 5) return { count: list.length };
    if (best.s - second < 2) return { count: list.length, ambiguous: true };
    return { count: list.length, found: { v: best.c.v, text: best.c.text, score: best.s } };
  }

  // ---------- login boxes ----------
  var USERISH = /user|login|logon|email|e-mail|online.?id|customer|member|account.?(id|name)|sign.?in|uid|username|access.?id|card.?number/i;
  var NOT_USER = /search|zip|postal|promo|coupon|query|keyword|otp|one.?time|code|pin|captcha|amount/i;
  function attrs(el) {
    var lab = "";
    try { if (el.labels && el.labels.length) lab = el.labels[0].textContent; } catch (e) {}
    return [el.name, el.id, el.getAttribute("autocomplete"), el.getAttribute("placeholder"),
      el.getAttribute("aria-label"), el.getAttribute("data-testid"), lab].join(" ");
  }
  function inputs() {
    return allEls(document).filter(function (e) {
      return e.tagName === "INPUT" && !e.disabled && !e.readOnly && visible(e);
    });
  }
  function fields() {
    var ins = inputs(), pw = null, user = null, bestUser = -1;
    ins.forEach(function (e) {
      var t = (e.type || "text").toLowerCase();
      if (t === "password" && !pw && !/new|confirm|repeat/i.test(attrs(e))) pw = e;
    });
    ins.forEach(function (e, i) {
      var t = (e.type || "text").toLowerCase();
      if (!/^(text|email|tel|)$/.test(t)) return;
      var a = attrs(e), s = 0;
      if (/username|email/i.test(e.getAttribute("autocomplete") || "")) s += 4;
      if (USERISH.test(a)) s += 3;
      if (NOT_USER.test(a)) s -= 5;
      if (pw) { // the text box right before the password box is almost always the user name
        var pos = e.compareDocumentPosition(pw);
        if (pos & 4) s += 2;
        var form = e.form || (e.closest && e.closest("form"));
        if (form && form === (pw.form || pw.closest("form"))) s += 1;
      }
      if (s >= 3 && s > bestUser) { bestUser = s; user = e; }
    });
    return { pw: pw, user: user };
  }
  function setValue(el, v) {
    el.focus();
    var proto = Object.getPrototypeOf(el), d = null;
    while (proto && !(d = Object.getOwnPropertyDescriptor(proto, "value"))) proto = Object.getPrototypeOf(proto);
    if (d && d.set) d.set.call(el, v); else el.value = v; // works with React / Angular controlled inputs
    ["input", "change"].forEach(function (t) { el.dispatchEvent(new Event(t, { bubbles: true })); });
    el.dispatchEvent(new Event("blur", { bubbles: false }));
  }
  var GO = /^(sign\s?in|sign\s?on|log\s?in|log\s?on|login|logon|continue|next|submit|go|enter|secure\s?(sign|log)\s?(in|on))\b/i;
  var NO_GO = /forgot|enrol|register|sign\s?up|create|help|cancel|reset|open an account|learn/i;
  function submitFor(field) {
    var form = field.form || (field.closest && field.closest("form"));
    var scope = form || document;
    var btns = allEls(scope).filter(function (b) {
      if (!visible(b) || b.disabled) return false;
      var tag = b.tagName, type = (b.getAttribute("type") || "").toLowerCase();
      var label = squash(b.textContent || b.value || b.getAttribute("aria-label") || "");
      if (NO_GO.test(label)) return false;
      if ((tag === "BUTTON" || tag === "INPUT") && type === "submit") return true;
      if (tag === "BUTTON" || (tag === "INPUT" && type === "button") || b.getAttribute("role") === "button" || tag === "A")
        return GO.test(label);
      return false;
    });
    // nearest one after the field wins
    for (var i = 0; i < btns.length; i++) if (field.compareDocumentPosition(btns[i]) & 4) return { btn: btns[i], form: form };
    return { btn: btns[0] || null, form: form };
  }
  function submit(field) {
    var s = submitFor(field);
    setTimeout(function () {
      try {
        if (s.btn) { s.btn.click(); return; }
        if (s.form) { if (s.form.requestSubmit) s.form.requestSubmit(); else s.form.submit(); return; }
        ["keydown", "keypress", "keyup"].forEach(function (t) {
          field.dispatchEvent(new KeyboardEvent(t, { key: "Enter", code: "Enter", keyCode: 13, which: 13, bubbles: true }));
        });
      } catch (e) {}
    }, 350);
    return true;
  }
  function hostOk(hosts) {
    if (location.protocol !== "https:") return false;
    var h = location.hostname.toLowerCase();
    for (var i = 0; i < (hosts || []).length; i++) {
      var a = String(hosts[i]).toLowerCase();
      if (h === a || h.slice(-(a.length + 1)) === "." + a) return true;
    }
    return false;
  }

  // ---------- teach: tap the balance ----------
  var teach = { on: false, picked: null, marked: [] };
  function unmark() {
    teach.marked.forEach(function (m) { m.el.style.outline = m.o; m.el.style.outlineOffset = m.oo; });
    teach.marked = [];
  }
  function markAll() {
    unmark();
    amounts().forEach(function (c) {
      teach.marked.push({ el: c.el, o: c.el.style.outline, oo: c.el.style.outlineOffset });
      c.el.style.outline = "2px dashed #2bd47d";
      c.el.style.outlineOffset = "2px";
    });
  }
  function nearest(ev) {
    var list = amounts(), t = ev.target, x = ev.clientX, y = ev.clientY;
    for (var i = 0; i < list.length; i++) if (list[i].el === t || contains(list[i].el, t)) return { c: list[i], list: list };
    // tapped a label or the box around an amount: take the one amount that shares its box
    for (var up = 0, box = t; box && box.nodeType === 1 && up < 3; up++, box = parentOf(box)) {
      var inside = list.filter(function (c) { return contains(box, c.el); });
      if (inside.length === 1) return { c: inside[0], list: list };
      if (inside.length > 1) break;
    }
    var best = null, bd = 1e9;
    list.forEach(function (c) {
      var r = c.el.getBoundingClientRect();
      var dx = Math.max(r.left - x, 0, x - r.right), dy = Math.max(r.top - y, 0, y - r.bottom);
      var d = Math.sqrt(dx * dx + dy * dy);
      if (d < bd) { bd = d; best = c; }
    });
    return bd <= 60 ? { c: best, list: list } : null;
  }
  function onTap(ev) {
    if (!teach.on) return;
    ev.preventDefault();
    ev.stopPropagation();
    if (ev.stopImmediatePropagation) ev.stopImmediatePropagation();
    if (ev.type !== "click") return;
    var hit = nearest(ev);
    if (!hit) { teach.picked = { miss: true }; return; }
    teach.picked = { v: hit.c.v, text: hit.c.text, anchor: describe(hit.c, hit.list) };
  }
  ["click", "pointerdown", "mousedown", "touchstart", "pointerup", "mouseup", "touchend"].forEach(function (t) {
    document.addEventListener(t, onTap, { capture: true, passive: false });
  });

  window.__ledgerBank = {
    v: 3,
    _setVisible: function (fn) { testVisible = fn; },
    // what's on the page now; never touches it
    scan: function (cfg) {
      cfg = cfg || {};
      var f = fields(), out = {
        url: location.href, host: location.hostname, https: location.protocol === "https:",
        pw: !!f.pw, user: !!f.user, userFilled: !!(f.user && f.user.value), hostOk: hostOk(cfg.hosts)
      };
      var b = findBalance(cfg.anchor);
      out.count = b.count;
      if (b.found) out.found = b.found;
      if (b.ambiguous) out.ambiguous = true;
      if (teach.on) markAll();
      if (teach.picked) { out.taught = teach.picked; teach.picked = null; }
      return JSON.stringify(out);
    },
    // fill what's asked for, only on the saved site over https, then press its sign-in button
    fill: function (cfg) {
      cfg = cfg || {};
      if (!hostOk(cfg.hosts)) return JSON.stringify({ refused: true });
      var f = fields(), did = { u: false, p: false, submitted: false };
      if (f.user && cfg.u != null) {
        var cur = f.user.value || "";
        if (cur !== cfg.u && !/[*•]/.test(cur)) { setValue(f.user, cfg.u); did.u = true; }
      }
      if (f.pw && cfg.p != null) { setValue(f.pw, cfg.p); did.p = true; }
      if (did.p) did.submitted = submit(f.pw);
      else if (f.user && !f.pw && cfg.u != null) did.submitted = submit(f.user);
      cfg = null;
      return JSON.stringify(did);
    },
    teach: function (on) {
      teach.on = !!on; teach.picked = null;
      if (teach.on) markAll(); else unmark();
      return JSON.stringify({ on: teach.on, count: amounts().length });
    },
    // test hooks
    _money: money, _amounts: function () { return amounts().map(function (c) { return c.v; }); }
  };
})();
