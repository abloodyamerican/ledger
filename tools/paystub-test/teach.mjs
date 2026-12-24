// Checks teaching the paystub reader: tap the fields once, and the next paystub from that layout reads by itself,
// even when lines move, columns swap or the photo is crooked. Every stub is made up. Needs only Node.
//   node tools/paystub-test/teach.mjs           run everything
//   node tools/paystub-test/teach.mjs moved     run the checks with "moved" in the name
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { layout, photo, openLedger } from "./reader.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const only = (process.argv[2] || "").toLowerCase();
let ran = 0, failed = 0;
const check = (name, fn) => {
  if (only && !name.toLowerCase().includes(only)) return;
  ran++;
  try { fn(); console.log("ok   " + name); }
  catch (e) { failed++; console.log("FAIL " + name + "\n     " + String(e.message).split("\n").slice(0, 14).join("\n     ")); }
};
const draw = (name, how) => photo(layout(fs.readFileSync(path.join(HERE, "stubs", name + ".txt"), "utf8")), how);
const job = (id, name, o = {}) => ({ id, name, freq: "biweekly", type: "ft", rates: [], earningTypes: [{ name: "Regular", rate: 0 }], dedTypes: [], taxTypes: [], ptoPlans: [], stubs: [], ...o });
const data = (o = {}) => ({ monthKey: "2026-12", settings: { notif: false, dueDays: 3 }, jobs: [job(900, "Northwind Sample"), job(901, "Example Widget")], ...o });
const open = saved => openLedger({ saved: saved || data(), today: "2026-12-20" });
const again = a => open(a.saved()); // close the app, open it again
const names = l => l.map(x => x.name);

// tap a number on the teaching screen, say what it is
function tap(a, text, kind, col, { whole = true, name } = {}) {
  const id = a.get(`(Object.values(trn.cells).find(c=>c.t===${JSON.stringify(text)})||{}).id`);
  assert(id, `"${text}" can't be tapped`);
  a.run(`trnTap("${id}"); trn.whole=${whole}; trnPickKind("${kind}"); trnSet("${col}")`);
  if (name) a.run(`trnName(${JSON.stringify(name)})`);
}
// a layout the automatic reader can't read at all: odd headings, taxes and deductions in one table
function teachOdd(a, jid = 900) {
  a.scan(jid, draw("odd-words"));
  a.run("trnOpen()");
  tap(a, "80.00", "earnings", "hours"); tap(a, "21.00", "earnings", "rate"); tap(a, "1,680.00", "earnings", "cur"); tap(a, "36,960.00", "earnings", "ytd");
  tap(a, "162.40", "taxes", "cur"); tap(a, "3,410.10", "taxes", "ytd");
  tap(a, "11.00", "deductions", "eeCur", { whole: false }); tap(a, "94.16", "deductions", "eeCur", { whole: false, name: "401k" });
  tap(a, "1,883.25", "total", "gross"); tap(a, "1,400.47", "total", "net");
  tap(a, "12/04/2026", "date", "payDate"); tap(a, "11/15/2026", "date", "start"); tap(a, "11/28/2026", "date", "end");
  a.run("trnSave()");
}
const lines = (F, k, ks) => Object.fromEntries(F[k].map(x => [x.name, ks.map(c => x[c])]));
const allOk = F => { const bad = F.scan.checks.filter(c => !c.ok); assert(F.scan.checks.length >= 2 && !bad.length, "totals: " + JSON.stringify(F.scan.checks)); };
function oddFirst(F) {
  assert.deepEqual([F.start, F.end, F.payDate], ["2026-11-15", "2026-11-28", "2026-12-04"]);
  assert.deepEqual(lines(F, "earnings", ["hours", "rate", "cur", "ytd"]), { Regular: [80, 21, 1680, 36960], "Extra Time": [5.5, 31.5, 173.25, 1953], "Phone Help": [0, 0, 30, 660] });
  assert.deepEqual(lines(F, "taxes", ["cur", "ytd"]), { "US Treasury": [162.4, 3410.1], "NC Revenue": [71.15, 1494.15], "Old Age Ins": [116.76, 2453.53], "Hosp Ins": [27.31, 573.81] });
  assert.deepEqual(lines(F, "deductions", ["eeCur", "eeYtd"]), { "Tooth Cover": [11, 242], "401k": [94.16, 1978.65] });
  allOk(F);
}
function oddMoved(F) {
  assert.deepEqual([F.start, F.end, F.payDate], ["2026-11-29", "2026-12-12", "2026-12-18"]);
  assert.deepEqual(lines(F, "earnings", ["hours", "rate", "cur", "ytd"]), { Regular: [72, 21, 1512, 38472], "Extra Time": [4, 31.5, 126, 2079], "Phone Help": [0, 0, 26, 686], "Night Time": [4, 24, 96, 96] });
  assert.deepEqual(lines(F, "taxes", ["cur", "ytd"]), { "US Treasury": [151.25, 3561.35], "NC Revenue": [66.9, 1561.05], "Old Age Ins": [109.12, 2562.65], "Hosp Ins": [25.52, 599.33] });
  assert.deepEqual(lines(F, "deductions", ["eeCur", "eeYtd"]), { "Tooth Cover": [11, 253], "401k": [88, 2066.65], "Eye Cover": [4.25, 4.25] });
  allOk(F);
}

check("a layout the automatic reader can't read offers teaching", () => {
  const a = open(); a.scan(900, draw("odd-words"));
  assert(a.html("sheetHost").includes("Teach this paystub"));
});
check("teach once: the sheet fills in from what was tapped", () => {
  const a = open(); teachOdd(a); const F = a.get("F");
  oddFirst(F); assert.deepEqual(F.scan.lost, []); assert(F.scan.taught);
  assert.equal(a.get("S.stubTpls.length"), 1); assert.deepEqual(a.alerts, []);
});
check("the next scan reads by itself after a restart, on a crooked sideways photo", () => {
  const a = open(); teachOdd(a); a.run("saveStub()");
  const b = again(a); const F = b.scan(900, draw("odd-words", { turn: 90, tilt: 1.5, curl: 12 }));
  oddFirst(F); assert.equal(F.scan.tpl.name, "Northwind Sample");
});
check("moved: tables swapped, columns swapped, a new pay line and a new deduction", () => {
  const a = open(); teachOdd(a); a.run("saveStub()");
  for (const how of [{}, { tilt: -2 }, { turn: 180, fan: 12 }]) oddMoved(again(a).scan(900, draw("odd-words-moved", how)));
});
check("moved: the automatic reading's layout, taught by saving its own guess", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen(); trnSave(); saveStub()");
  const F = again(a).scan(901, draw("side-by-side-moved", { tilt: 1 }));
  assert.equal(F.scan.tpl.name, "Example Widget"); assert.equal(F.scan.checks.length, 4); allOk(F);
  assert.deepEqual(F.earnings.find(e => e.name === "Shift Premium").cur, 40);
  assert.deepEqual(F.deductions.find(d => d.name === "401k Plan").erCur, 50.9);
});
check("moved, and one column's heading couldn't be read", () => {
  const a = open(); teachOdd(a); a.run("saveStub()");
  const boxes = draw("odd-words-moved"); boxes.splice(boxes.findIndex(b => b.t === "Now"), 1);
  const F = again(a).scan(900, boxes); assert.deepEqual(lines(F, "taxes", ["cur", "ytd"])["US Treasury"], [151.25, 3561.35]);
});
check("smudged line names still land on your lines", () => {
  const a = open(); teachOdd(a); a.run("saveStub()");
  const F = again(a).scan(900, draw("odd-words", { misread: [["US Treasury", "US Treasvry"], ["Savings Plan", "Savlngs Plan"]] }));
  oddFirst(F);
});
check("two jobs, two templates: each stub picks its own", () => {
  const a = open(); teachOdd(a); a.run("saveStub(); closeSheet()");
  a.scan(901, draw("side-by-side")); assert.equal(a.get("F.scan.tpl"), null, "the odd-words template must not claim another layout");
  a.run("trnOpen(); trnSave(); saveStub()");
  assert.deepEqual(names(a.get("S.stubTpls")), ["Northwind Sample", "Example Widget"]);
  const b = again(a);
  assert.equal(b.scan(900, draw("odd-words")).scan.tpl.name, "Northwind Sample"); b.run("closeSheet(); stDraftClear()");
  assert.equal(b.scan(901, draw("side-by-side", { tilt: 2 })).scan.tpl.name, "Example Widget"); b.run("closeSheet(); stDraftClear()");
  assert.equal(b.scan(901, draw("one-table")).scan.tpl, null, "a third layout matches neither");
  assert(b.html("sheetHost").includes("No template fits this layout yet"));
});
check("read with: switch between a template and the automatic reading", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen(); trnSave()");
  a.run("stubReread('auto')"); assert.equal(a.get("F.scan.tpl"), null);
  a.run("stubReread(String(S.stubTpls[0].id))"); assert.equal(a.get("F.scan.tpl.name"), "Example Widget");
  assert.equal(a.get("F.earnings.length"), 4, "reading it again doesn't pile up lines"); assert.deepEqual(a.confirms, []);
  a.run("stSet('earnings',0,'cur',1441); stubReread('auto')"); assert.equal(a.confirms.length, 1, "asks before replacing what you typed");
});
check("the automatic reading wins when it adds up and the template doesn't", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen()");
  a.run("trnSave(); saveStub(); stubScanDrop(); closeSheet(); S.stubTpls[0].tables.find(t=>t.s==='taxes').cols.forEach(c=>{ c.k=c.k==='cur'?'ytd':'cur'; }); persist()");
  const F = again(a).scan(901, draw("side-by-side"));
  assert.equal(F.scan.tpl, null); assert.equal(F.scan.why, "auto"); allOk(F);
});
check("a line you left out stays out, even though the total then differs", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen()");
  a.run("var __c=Object.values(trn.cells).find(c=>c.t==='141.20'); trnTap(__c.id); trnClear(true); trnSave(); saveStub(); stubScanDrop(); closeSheet()");
  const F = again(a).scan(901, draw("side-by-side", { tilt: 1 }));
  assert.equal(F.scan.tpl.name, "Example Widget"); assert(!names(F.taxes).includes("Federal Income"));
});
check("a field tapped wrong and moved: one tap fixes the column", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen()");
  tap(a, "1,440.00", "earnings", "ytd"); assert.equal(a.get("Object.values(trn.tags).filter(g=>g.s==='earnings'&&g.k==='cur').length"), 0);
  tap(a, "1,440.00", "earnings", "cur"); tap(a, "31,680.00", "earnings", "ytd"); a.run("trnSave()");
  const F = a.get("F"); allOk(F); assert.deepEqual(F.earnings.map(e => e.ytd), [31680, 1350, 640, 550]);
});
check("a line called a tax is really a deduction: the whole line changes", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen()"); tap(a, "58.30", "deductions", "eeCur", { whole: false }); a.run("trnSave()");
  assert.deepEqual(lines(a.get("F"), "deductions", ["eeCur", "eeYtd"])["State Income"], [58.3, 1282.6]);
  assert(!names(a.get("F.taxes")).includes("State Income"));
});
check("a total isn't swept up with its column, whatever it's called", () => {
  const a = open(); teachOdd(a); const all = JSON.stringify(a.get("F"));
  assert(!all.includes('"All Held"') || !names(a.get("F.taxes")).concat(names(a.get("F.deductions"))).includes("All Held"));
});
check("corrections after a scan teach the template", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen(); trnSave(); saveStub(); stubScanDrop(); closeSheet()");
  const b = again(a); b.scan(901, draw("side-by-side"));
  b.run("stSet('taxes',3,'name','NC State'); F.deductions.splice(3,1); saveStub()");
  assert(b.html("sheetHost").includes("Teach the scanner what you fixed?")); b.run("stubTeachYes()");
  assert.equal(b.get("S.stubTpls.length"), 1);
  const F = again(b).scan(901, draw("side-by-side", { tilt: 1 }));
  assert(names(F.taxes).includes("NC State")); assert.equal(F.scan.tpl.name, "Example Widget");
  assert.equal(F.deductions.find(d => d.name === "Vision Plan").eeCur, 0, "the line you deleted isn't read again");
});
check("fixing a misread digit isn't offered as teaching", () => {
  const a = open(); a.scan(901, draw("side-by-side", { misread: [["64.10", "84.70"]] }));
  a.run("stSet('deductions',1,'eeCur',64.1); saveStub()"); assert.equal(a.html("sheetHost"), "");
});
check("teaching again keeps lines this check didn't have", () => {
  const a = open(); teachOdd(a); a.run("saveStub(); stubScanDrop(); closeSheet()");
  a.scan(900, draw("odd-words-moved")); a.run("trnOpen(); trnSave(); saveStub(); stubScanDrop(); closeSheet()");
  const rows = a.get("S.stubTpls[0].tables.flatMap(t=>t.rows.filter(r=>!r.skip).map(r=>r.t))");
  for (const n of ["Base Time", "Extra Time", "Night Time", "Phone Help", "Eye Cover", "Hosp Ins"]) assert(rows.includes(n), n);
  const F = again(a).scan(900, draw("odd-words")), now = k => names(F[k]).length && F[k].filter(x => x.cur || x.eeCur).map(x => x.name).sort();
  allOk(F); assert.deepEqual([now("earnings"), now("deductions")], [["Extra Time", "Phone Help", "Regular"], ["401k", "Tooth Cover"]]);
  oddMoved(again(a).scan(900, draw("odd-words-moved")));
});
check("saved paystubs and balances aren't touched by teaching", () => {
  const st = { id: 5, payDate: "2026-11-20", gross: 100, net: 80, pct: 20, hours: 5, earnings: [{ name: "Regular", hours: 5, rate: 20, cur: 100, ytd: 100 }], deductions: [], taxes: [{ name: "Tax", cur: 20, ytd: 20 }], pto: [], summary: { cur: {}, ytd: {} } };
  const a = open(data({ jobs: [job(900, "Northwind Sample", { stubs: [st] })], cash: [{ id: 1, name: "Checking", amt: 500 }] }));
  const was = a.get("[S.jobs[0].stubs,S.cash]"); teachOdd(a); a.run("editing=null; closeSheet()");
  assert.deepEqual(a.get("[S.jobs[0].stubs,S.cash]"), was);
  a.run("openTpls(); openTpl(0); tplRow(0,0,0,'Base'); tplDrop(0,0,1); tplDropOne(0,0); tplSet(0,'name','Renamed'); tplDel(0)");
  assert.deepEqual(a.get("[S.jobs[0].stubs,S.cash]"), was); assert.equal(a.get("S.stubTpls.length"), 0);
  a.run("doUndo()"); assert.equal(a.get("S.stubTpls.length"), 1, "a deleted template can be undone");
});
check("a template holds no amounts", () => {
  const a = open(); teachOdd(a); const t = JSON.stringify(a.get("S.stubTpls[0]"));
  for (const v of ["1,680.00", "1680", "36960", "162.4", "1400.47", "1,400.47", "1883.25"]) assert(!t.includes(v), v);
  assert(t.length < 8000, "size " + t.length);
});
check("templates: rename a line, leave one out", () => {
  const a = open(); teachOdd(a); a.run("saveStub(); stubScanDrop(); closeSheet(); tplRow(0,0,1,'Overtime'); tplDrop(0,0,2)");
  a.run("openTpl(0)"); assert(a.html("sheetHost").includes("left out"));
  const F = again(a).scan(900, draw("odd-words")); assert(names(F.earnings).includes("Overtime"));
  assert(!F.earnings.some(e => e.name === "Phone Help" && e.cur > 0));
});
check("broken template data in a backup is dropped, not fatal", () => {
  const good = (() => { const a = open(); teachOdd(a); return a.get("S.stubTpls[0]"); })();
  const a = open(data({ stubTpls: [null, 5, {}, { tables: 3 }, { tables: [{ s: "nope" }, null], anchors: [["x"]] }, good] }));
  oddFirst(a.scan(900, draw("odd-words"))); assert(a.get("S.stubTpls").every(t => Array.isArray(t.ones)));
});
check("Back closes the number first, then asks before dropping what you taught", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen()"); tap(a, "120.00", "earnings", "ytd", { whole: false });
  assert.equal(a.run("ledgerBack()"), true); assert(a.get("!!trn")); assert.equal(a.run("ledgerBack()"), true);
  assert.equal(a.get("trn"), null); assert.equal(a.confirms.length, 1); assert(a.html("sheetHost").includes("Earnings"), "back on the paystub");
});
check("a tap near a number picks the closest one", () => {
  const a = open(); a.scan(901, draw("side-by-side")); a.run("trnOpen()");
  const [x, y] = a.get("(()=>{ const q=trnQuad(Object.values(trn.cells).find(c=>c.t==='120.00')); return [q[2]+6,q[5]+3]; })()");
  assert.equal(a.get(`trn.cells[trnNear(${x},${y},40)].t`), "120.00"); assert.equal(a.get("trnNear(-500,-500,40)"), null);
});
check("the phone's own word positions put figures in the right column", () => {
  // one long text line whose words aren't evenly spread. Counting letters would guess wrong.
  const a = open(), box = { t: "Regular Pay 72.00 1,440.00", pts: [0, 0, 1000, 0, 1000, 24, 0, 24], x0: 0, x1: 1000, y0: 0, y1: 24, pg: 0, f: [0, 0.08, 0.09, 0.12, 0.5, 0.55, 0.9, 1] };
  a.run("globalThis.B=" + JSON.stringify([box]));
  assert.deepEqual(a.get("scanGrid(B)[0].toks.map(t=>[t.t,Math.round(t.x0),Math.round(t.x1)])"), [["Regular", 0, 80], ["Pay", 90, 120], ["72.00", 500, 550], ["1,440.00", 900, 1000]]);
  a.run("B[0].f=[0,1]"); assert.equal(a.get("scanGrid(B)[0].toks.length"), 4, "a wrong count is ignored");
});

console.log(`\n${ran - failed} of ${ran} teaching checks passed` + (failed ? `, ${failed} FAILED` : ""));
process.exit(failed ? 1 : 0);
