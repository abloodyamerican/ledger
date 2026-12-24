// Every check a release has to pass, in one command:
//   node tools/check.mjs
//   node tools/check.mjs --fix     also refreshes ledger-blank.html from the app's page
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";

const ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), "..");
const at = f => path.join(ROOT, f);
const results = [];

// 1. ledger-blank.html is the app's page with its own storage key
const KEY = 'const KEY = "ledger-v1";';
const page = fs.readFileSync(at("app/src/main/assets/ledger.html"), "utf8");
const want = page.replace(KEY, 'const KEY = "ledger-blank-v1";');
const same = f => f.replace(/\r/g, "");
if (page.split(KEY).length !== 2) results.push(["FAIL", "ledger-blank.html", `couldn't find ${KEY} in ledger.html`]);
else if (same(fs.readFileSync(at("ledger-blank.html"), "utf8")) === same(want)) results.push(["ok", "ledger-blank.html"]);
else if (process.argv.includes("--fix")) { fs.writeFileSync(at("ledger-blank.html"), want); results.push(["ok", "ledger-blank.html (refreshed)"]); }
else results.push(["FAIL", "ledger-blank.html", "it's behind ledger.html. Run: node tools/check.mjs --fix"]);

// 2. tests that need nothing but Node
run("tools/paystub-test/check.mjs");
run("tools/paystub-test/teach.mjs");
run("tools/money-test/check.mjs");
run("tools/release-test.mjs");

// 3. page tests, which need the jsdom package somewhere Node can find it
const pages = fs.readdirSync(at("tools/bank-test")).filter(f => /^test-.*\.js$/.test(f)).map(f => "tools/bank-test/" + f);
let jsdom = true;
try { createRequire(at("tools/bank-test/x.js")).resolve("jsdom"); } catch { jsdom = false; }
for (const f of pages) jsdom ? run(f) : results.push(["SKIP", f, ""]);

console.log("\n" + results.map(([r, name, why]) => r.padEnd(5) + name + (why ? "\n     " + why : "")).join("\n"));
if (!jsdom) console.log(`\n${pages.length} page tests were skipped because jsdom isn't installed (npm install jsdom).`);
const bad = results.filter(r => r[0] === "FAIL").length;
console.log(bad ? `\n${bad} FAILED` : "\nAll checks that ran passed");
process.exit(bad ? 1 : 0);

function run(file) {
  console.log("\n== " + file);
  const r = spawnSync(process.execPath, [at(file)], { cwd: ROOT, stdio: "inherit", timeout: 120000 });
  results.push([r.status === 0 ? "ok" : "FAIL", file, r.status === 0 ? "" : "see its output above"]);
}
