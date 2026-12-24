// Runs Ledger's own paystub reader without a phone. No packages needed, only Node.
//   layout(text)      turns a stub drawn as plain text into the word boxes the phone's text reader sends
//   photo(boxes, how) tilts, turns or curls those boxes the way a real photo does
//   openLedger()      loads the real ledger.html, so the code under test is the code in the app
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const PAGE = path.join(HERE, "../../app/src/main/assets/ledger.html");
const CW = 12, RH = 40, TH = 24; // one letter's width, one row's height, the text's height (pixels)

// Two or more spaces separate two pieces of text. Columns line up the way you draw them.
export function layout(text) {
  const cells = [];
  text.replace(/\r/g, "").split("\n").forEach((line, row) => {
    for (const m of line.matchAll(/\S+(?: \S+)*/g)) cells.push({ t: m[0], row, col: m.index });
  });
  return cells;
}

function theOne(cells, text) {
  const hit = cells.filter(c => c.t === text);
  if (hit.length !== 1) throw new Error(`"${text}" is on the stub ${hit.length} times, it has to be there exactly once`);
  return hit[0];
}

// how: { misread: [["3.98","3.38"]], slide: [["11/20/2026", 1]], drop: ["CURRENT"], pages: [[1,20],[15,40]],
//        copy: true, turn: 90, tilt: 1.5, curl: 20, fan: 15 }
export function photo(cells, how = {}) {
  cells = cells.map(c => ({ ...c }));
  for (const [from, to] of how.misread || []) {
    // numbers are right-aligned on a stub, so a longer or shorter misread keeps its right edge
    const c = theOne(cells, from);
    if (/^[\d$.,-]/.test(from)) c.col += from.length - to.length;
    c.t = to;
  }
  for (const [text, rows] of how.slide || []) theOne(cells, text).row += rows;
  for (const text of how.drop || []) cells.splice(cells.indexOf(theOne(cells, text)), 1);
  if (how.copy) { // the whole stub printed again lower on the same page
    const down = Math.max(...cells.map(c => c.row)) + 3;
    cells.push(...cells.map(c => ({ ...c, row: c.row + down })));
  }

  const pages = how.pages || [[1, Infinity]];
  const rad = ((how.turn || 0) + (how.tilt || 0)) * Math.PI / 180;
  const W = Math.max(...cells.map(c => c.col + c.t.length)) * CW;
  const H = (Math.max(...cells.map(c => c.row)) + 1) * RH;
  const bend = (x, y) => {
    const X = x / W - 0.5, Y = y / H - 0.5;
    return [x, y + (how.curl || 0) * 4 * (0.25 - X * X) + (how.fan || 0) * X * Y * 4];
  };
  const turn = ([x, y]) => [x * Math.cos(rad) - y * Math.sin(rad) + 5000, x * Math.sin(rad) + y * Math.cos(rad) + 5000];
  const out = [];
  pages.forEach(([first, last], pg) => {
    for (const c of cells) {
      if (c.row + 1 < first || c.row + 1 > last) continue;
      const x0 = c.col * CW, x1 = x0 + c.t.length * CW, y0 = c.row * RH, y1 = y0 + TH;
      const pts = [[x0, y0], [x1, y0], [x1, y1], [x0, y1]].map(([x, y]) => turn(bend(x, y)).map(Math.round));
      const xs = pts.map(p => p[0]), ys = pts.map(p => p[1]);
      out.push({ t: c.t, pg, x0: Math.min(...xs), y0: Math.min(...ys), x1: Math.max(...xs), y1: Math.max(...ys), pts: pts.flat() });
    }
  });
  return out;
}

// The page needs a browser. This is just enough of one to load it and run a scan.
// setNow() moves the clock while the app stays open; confirms holds every yes/no question it asked
export function openLedger({ saved = null, today = "2026-11-25" } = {}) {
  const html = fs.readFileSync(PAGE, "utf8");
  const src = html.slice(html.indexOf("<script>") + 8, html.lastIndexOf("</script>"));
  const key = /const KEY = "([^"]+)"/.exec(html)[1];
  const at = day => new Date(day.includes("T") ? day : day + "T10:00:00").getTime();
  let now = at(today);
  class FakeDate extends Date { constructor(...a) { a.length ? super(...a) : super(now); } static now() { return now; } }
  const store = saved ? { [key]: JSON.stringify(saved) } : {};
  const els = {}, alerts = [], confirms = [];
  const el = id => ({ id, innerHTML: "", value: "", textContent: "", className: "", style: {}, dataset: {},
    classList: { add() {}, remove() {}, toggle() {}, contains: () => false },
    addEventListener() {}, setAttribute() {}, appendChild() {}, focus() {}, click() {}, select() {}, remove() {},
    querySelector: () => null, querySelectorAll: () => [], getBoundingClientRect: () => ({ top: 0, left: 0, width: 0, height: 0 }) });
  const w = {
    console, Date: FakeDate, setTimeout() {}, clearTimeout() {}, setInterval() {}, requestAnimationFrame() {},
    localStorage: { getItem: k => store[k] ?? null, setItem: (k, v) => { store[k] = String(v); }, removeItem: k => { delete store[k]; } },
    document: { getElementById: id => els[id] ||= el(id), querySelector: () => null, querySelectorAll: () => [],
      createElement: () => el(""), addEventListener() {}, body: el("body"), documentElement: el("html"), execCommand: () => true },
    navigator: {}, alert: m => alerts.push(String(m)), confirm: m => { confirms.push(String(m)); return true; }, scrollTo() {}, scrollY: 0, innerWidth: 400, innerHeight: 800,
    addEventListener() {}, matchMedia: () => ({ matches: false, addEventListener() {} }),
    Android: { notify() {}, setSchedule() {}, autoBackup() {}, listBackups: () => "[]", bankStatus: () => "{}", scanDocument() {}, scanDocumentFor() {} },
  };
  w.window = w;
  vm.createContext(w);
  vm.runInContext(src, w, { filename: "ledger.html" });
  const run = code => vm.runInContext(code, w);
  const plain = v => JSON.parse(JSON.stringify(v ?? null));
  return {
    run, alerts, confirms,
    setNow(day) { now = at(day); },
    saved: () => JSON.parse(store[key]),
    get: code => plain(run(code)),
    html: id => String(els[id]?.innerHTML ?? ""),
    read(boxes) {
      w.__boxes = JSON.stringify(boxes);
      return tidy(plain(run("(()=>{ const g=scanGrid(JSON.parse(__boxes)), r=g.map(x=>x.text); return {rows:r,stub:parseStub(r,g)}; })()")));
    },
    // the same photo again with one amount read differently. The rows are only worked out once, so it's quick.
    rereader(boxes) {
      w.__boxes = JSON.stringify(boxes);
      run("globalThis.__grid=JSON.stringify(scanGrid(JSON.parse(__boxes)))");
      return (from, to) => {
        w.__swap = [from, to];
        return tidy(plain(run(`(()=>{ const g=JSON.parse(__grid), [a,b]=__swap;
          g.forEach(r=>{ r.text=r.text.split(a).join(b); r.toks.forEach(t=>{ if(t.t===a) t.t=b; }); });
          const r=g.map(x=>x.text); return {rows:r,stub:parseStub(r,g)}; })()`)));
      };
    },
    scan(jobId, boxes) { // the whole trip: pick the job, take the photo, fill in the paystub sheet
      w.__boxes = JSON.stringify(boxes);
      run(`scanChooser("paystub",${+jobId},false); scanGo("camera"); ledgerScanResult({lines:JSON.parse(__boxes)})`);
      return plain(run("F"));
    },
  };
}

// one short line per row, so a failed check is easy to read
function tidy({ rows, stub: p }) {
  const one = k => p.totals[k] ? p.totals[k][0] : null;
  return {
    rows,
    result: {
      dates: { start: p.start, end: p.end, payDate: p.payDate },
      earnings: p.earnings.map(e => [e.name, e.rate, e.hours, e.cur, e.ytd]),
      taxes: p.taxes.map(t => [t.name, t.cur, t.ytd]),
      deductions: p.deductions.map(d => [d.name, d.eeCur, d.eeYtd, d.erCur]),
      pto: p.pto.map(t => [t.plan, t.taken, t.bal]),
      totals: { gross: one("gross"), tax: one("tax"), ded: one("ded"), net: one("net") },
      fixes: (p.fixes || []).map(f => [f.name, f.from, f.to]),
    },
  };
}
