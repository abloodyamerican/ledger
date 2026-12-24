// Checks the paystub reader in seconds, with no phone and no APK. Everything here is made up.
//   node tools/paystub-test/check.mjs                 run every case
//   node tools/paystub-test/check.mjs tilt            run only the cases with "tilt" in the name
//   node tools/paystub-test/check.mjs --read FILE     show what the reader makes of a stub drawn as text
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { layout, photo, openLedger } from "./reader.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const args = process.argv.slice(2);

if (args[0] === "--read") {
  if (!args[1]) { console.error("Give it a file: node tools/paystub-test/check.mjs --read tools/paystub-test/private/mine.txt"); process.exit(2); }
  const { rows, result } = openLedger().read(photo(layout(fs.readFileSync(args[1], "utf8"))));
  console.log("Rows the reader saw:\n  " + rows.join("\n  ") + "\n\nWhat it made of them:\n" + show(result));
  process.exit(0);
}

const stub = name => layout(fs.readFileSync(path.join(HERE, "stubs", name + ".txt"), "utf8"));
const { expected, cases } = JSON.parse(fs.readFileSync(path.join(HERE, "cases.json"), "utf8"));
const picked = cases.filter(c => !args[0] || c.name.toLowerCase().includes(args[0].toLowerCase()));
if (!picked.length) { console.error(`No case has "${args[0]}" in its name.`); process.exit(2); }

let failed = 0, gaps = 0;
for (const c of picked) {
  const problems = [];
  try {
    const app = openLedger({ saved: c.saved, today: c.today });
    const boxes = photo(stub(c.stub), c.photo);
    if (c.sheet) compare(sheet(app.scan(c.saved.jobs[0].id, boxes)), c.sheet, problems);
    else compare(app.read(boxes).result, { ...expected[c.stub], ...c.expect }, problems);
    if (app.alerts.length) problems.push("the app showed: " + app.alerts.join(" | "));
  } catch (e) { problems.push(e.message); }
  // "gap" marks something the reader is known to miss. It's reported but doesn't stop a release.
  if (c.gap && problems.length) { gaps++; console.log(`gap   ${c.name}\n        ${c.gap}`); continue; }
  if (c.gap) problems.push('this works now: take "gap" off this case so it stays that way');
  if (problems.length) failed++;
  console.log((problems.length ? "FAIL  " : "ok    ") + c.name + problems.map(p => "\n        " + p).join(""));
}
console.log(`\n${picked.length - failed - gaps} of ${picked.length} paystub cases passed` + (gaps ? `, ${gaps} known gap${gaps > 1 ? "s" : ""}` : "") + (failed ? `, ${failed} FAILED` : ""));
process.exit(failed ? 1 : 0);

function compare(got, want, problems) {
  for (const k of Object.keys(want)) {
    const list = Array.isArray(want[k]);
    const g = Object.entries(got[k] ?? {}).map(([i, v]) => [i, JSON.stringify(v)]), w = Object.entries(want[k]).map(([i, v]) => [i, JSON.stringify(v)]);
    const gs = new Map(g), ws = new Map(w);
    for (const i of new Set([...ws.keys(), ...gs.keys()])) {
      if (gs.get(i) !== ws.get(i)) problems.push(`${k}${list ? " line " + (+i + 1) : " " + i}: expected ${ws.get(i) ?? "nothing"}, got ${gs.get(i) ?? "nothing"}`);
    }
  }
}
// what the paystub sheet shows after a scan
function sheet(F) {
  const s = F.scan || {};
  return {
    earnings: F.earnings.map(e => [e.name, e.rate, e.hours, e.cur, e.ytd]),
    taxes: F.taxes.map(t => [t.name, t.cur, t.ytd]),
    deductions: F.deductions.map(d => [d.name, d.eeCur, d.eeYtd]),
    checks: (s.checks || []).map(c => [c.label, c.read, c.printed, c.ok]),
    added: (s.added || []).map(a => a.name),
  };
}
function show(r) {
  return Object.entries(r).map(([k, v]) => k + (Array.isArray(v) ? v.map(x => "\n  " + JSON.stringify(x)).join("") || " none" : " " + JSON.stringify(v))).join("\n");
}
