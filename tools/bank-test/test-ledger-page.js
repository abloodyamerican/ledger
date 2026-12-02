// Tests the Ledger page side of auto update with a fake Android bridge (no phone, no bank).
// Run: node tools/bank-test/test-ledger-page.js  (needs jsdom on NODE_PATH)
const fs = require("fs"), path = require("path"), assert = require("assert");
const { JSDOM } = require("jsdom");
const html = fs.readFileSync(path.join(__dirname, "../../app/src/main/assets/ledger.html"), "utf8");
const calls = [];
let status = {};
const dom = new JSDOM(html, {
  url: "https://ledger.test/", runScripts: "dangerously", pretendToBeVisual: true,
  beforeParse(w) {
    w.localStorage.setItem("ledger-v1", JSON.stringify({
      cash: [{ id: 1, name: "Test Checking", amt: 100, url: "example-cu.test", apy: 0 }, { id: 2, name: "No Link", amt: 5 }],
      credit: [{ id: 3, name: "Test Card", debt: 50, limit: 1000, apr: 20, url: "https://www.example-card.test/login" }]
    }));
    w.confirm = () => true; w.alert = () => {};
    w.Android = {
      bankStatus: () => JSON.stringify(status),
      bankSetup: (...a) => calls.push(["setup", ...a]),
      bankRun: j => calls.push(["run", JSON.parse(j)]),
      bankTeach: (...a) => calls.push(["teach", ...a]),
      bankForget: k => calls.push(["forget", k]),
      notify() {}, setSchedule() {}, listBackups: () => "[]", autoBackup() {}
    };
  }
});
const w = dom.window;
let n = 0; const ok = m => { n++; console.log("ok -", m); };
const sheet = () => w.document.getElementById("sheetHost").innerHTML;

assert(w.eval("S") && w.eval("S").cash.length === 2, "app booted with test data");
w.openEdit("cash", 1);
assert(sheet().includes("Turn on auto update from example-cu.test"));
w.autoTurnOn();
assert.deepStrictEqual(calls.pop(), ["setup", "cash:1", "example-cu.test", "Test Checking"]);
assert.strictEqual(sheet(), "", "sheet closes so a stale form can't overwrite the new balance");
ok("offers auto update on an account with a site link and starts setup");

w.openEdit("cash", 2);
assert(sheet().includes("Add the site link above"));
w.closeSheet();
ok("asks for a site link first on an account without one");

status = { "cash:1": { site: "example-cu.test", login: true, trained: true, lastAt: Date.now(), lastOk: true, lastMsg: "" },
           "credit:3": { site: "example-card.test", login: true, trained: false, lastAt: 0, lastOk: false, lastMsg: "" } };
w.openEdit("credit", 3);
assert(sheet().includes("On for example-card.test") && sheet().includes("tap the balance once"));
w.autoTeach();
assert.strictEqual(calls.pop()[0], "teach");
w.openUpdateBalances();
assert(sheet().includes("Auto update 2 accounts"));
w.autoRunAll();
const run = calls.pop();
assert.strictEqual(run[0], "run");
assert.strictEqual(JSON.stringify(run[1].map(x => x.key)), '["cash:1","credit:3"]');
ok("Update balances runs every account that has it on");

w.ledgerBankResult({ mode: "run", results: [
  { key: "cash:1", ok: true, amount: 2418.07 }, { key: "credit:3", ok: false, msg: "Skipped" }] });
assert.strictEqual(w.eval("S").cash[0].amt, 2418.07);
assert.strictEqual(w.eval("S").credit[0].debt, 50);
assert(w.eval("banner").includes("Test Checking $2,418.07") && w.eval("banner").includes("Test Card: Skipped"), w.eval("banner"));
assert.strictEqual(w.eval("S").log[0].action, "auto updated");
w.doUndo();
assert.strictEqual(w.eval("S").cash[0].amt, 100);
ok("applies read balances as one undoable change and reports skips");

const saved = w.localStorage.getItem("ledger-v1");
assert(!/bank|lid|anchor|password/i.test(JSON.stringify(JSON.parse(saved).cash)), "no auto update data in saved accounts");
ok("nothing about logins is stored in Ledger's data");

w.openEdit("credit", 3);
w.autoTurnOff();
assert.deepStrictEqual(calls.pop(), ["forget", "credit:3"]);
ok("turn off deletes the saved login");
console.log(`\n${n} passed`);
w.close(); process.exit(0);
