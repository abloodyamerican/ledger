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
      cash: [{ id: 1, name: "Test Checking", amt: 100, url: "example-cu.test", apy: 0 }, { id: 2, name: "No Link", amt: 5 },
             { id: 4, name: "Test Wallet", amt: 20, url: "exampleapp://home" }],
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
(async () => {

assert(w.eval("S") && w.eval("S").cash.length === 3, "app booted with test data");
w.openEdit("cash", 1);
assert(sheet().includes("Turn on auto update from example-cu.test"));
w.autoTurnOn();
assert.deepStrictEqual(calls.pop(), ["setup", "cash:1", "example-cu.test", "Test Checking"]);
assert.strictEqual(sheet(), "", "sheet closes so a stale form can't overwrite the new balance");
ok("offers auto update on an account with a site link and starts setup");

w.openEdit("cash", 2);
assert(sheet().includes("Add the site or app link above"));
w.closeSheet();
ok("asks for a site link first on an account without one");

status = { "cash:1": { site: "example-cu.test", login: true, trained: true, lastAt: Date.now(), lastOk: true, lastMsg: "" },
           "credit:3": { site: "example-card.test", login: true, trained: false, lastAt: 0, lastOk: false, lastMsg: "" } };
w.openEdit("credit", 3);
assert(sheet().includes("On for example-card.test") && sheet().includes("tap the balance once"));
w.autoTeach();
assert.strictEqual(calls.pop()[0], "teach");
w.openUpdateBalances();
assert(sheet().includes("Update all 2 accounts"), sheet());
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
// ---------- reading a balance from an app ----------
let appSt = {}; const modes = {};
Object.assign(w.Android, {
  appStatus: () => JSON.stringify(appSt),
  appLinkInfo: u => JSON.stringify(/^exampleapp:/.test(u) ? { kind: "app", label: "Example Pay", installed: true } : { kind: "site", label: "", installed: false }),
  appSetMode: (k, m) => { calls.push(["mode", k, m]); appSt[k] = { ...(appSt[k] || {}), mode: m === "auto" ? "" : m }; },
  appTurnOn: (...a) => calls.push(["appOn", ...a]),
  appRun: (...a) => calls.push(["appRun", ...a]),
  appTeach: (...a) => calls.push(["appTeach", ...a]),
  appTurnOff: k => { calls.push(["appOff", k]); appSt[k] = { mode: (appSt[k] || {}).mode || "" }; }
});
w.openEdit("cash", 4);
assert(sheet().includes("Link opens: <b>Example Pay</b>") && sheet().includes("Read the balance from Example Pay?"), sheet());
w.appTurnOn();
assert.deepStrictEqual(calls.pop(), ["appOn", "cash:4", "exampleapp://home", "Test Wallet"]);
ok("an app link is detected as an app and offers to read the balance from it");

w.openEdit("cash", 1);
assert(sheet().includes("Link opens: <b>a website</b>") && sheet().includes("Use app instead"));
w.autoSetMode("app");
assert.deepStrictEqual(calls.pop(), ["mode", "cash:1", "app"]);
assert(sheet().includes("(your choice)") && sheet().includes("Let Ledger pick") && sheet().includes("Read the balance from the app?"), sheet());
w.autoSetMode("auto");
calls.pop();
assert(sheet().includes("(Ledger's pick)") && sheet().includes("On for example-cu.test"));
w.closeSheet();
ok("the App/Website switch overrides what Ledger picked");

appSt["cash:4"] = { mode: "", on: true, picked: false, lastAt: 0, lastOk: false, lastMsg: "" };
w.eval("APP_ST=null");
w.openEdit("cash", 4);
assert(sheet().includes("On for Example Pay") && sheet().includes("tap Read now"));
w.appRunOne();
assert.deepStrictEqual(calls.pop(), ["appRun", "cash:4", "exampleapp://home", "Test Wallet"]);
w.openUpdateBalances();
assert(sheet().includes("📱 Test Wallet") && sheet().includes("Update all 3 accounts"), sheet());
w.autoRunAll();
assert.strictEqual(JSON.stringify(calls.pop()[1].map(x => x.key)), '["cash:1","credit:3"]', "app accounts are not sent to the website reader");
ok("Update all counts site and app accounts together");
w.ledgerBankResult({ mode: "run", results: [{ key: "cash:1", ok: true, amount: 300 }, { key: "credit:3", ok: false, msg: "Skipped" }] });
assert(w.eval("banner").includes("Next: Test Wallet"), w.eval("banner"));
await new Promise(r => setTimeout(r, 1700));
assert.deepStrictEqual(calls.pop(), ["appRun", "cash:4", "exampleapp://home", "Test Wallet"], "the app account runs after the sites");
w.ledgerBankResult({ mode: "app", results: [{ key: "cash:4", ok: true, amount: "57.25" }] });
assert.strictEqual(w.eval("S").cash[2].amt, 57.25);
assert(w.eval("banner").includes("Updated from the app: Test Wallet $57.25") && w.eval("banner").includes("Test Checking $300.00"), w.eval("banner"));
assert.strictEqual(w.localStorage.getItem("ledger-v1-autoq"), null, "queue cleared when done");
ok("after the sites, Update all opens each app account in turn and keeps every line");

// stopping partway: leaving an app before it's read stops the rest
appSt["cash:5"] = { mode: "", on: true };
w.eval("S.cash.push({id:5,name:'Test Wallet 2',amt:1,url:'exampleapp://two'});APP_ST=null");
w.autoRunAll(); calls.pop();
w.ledgerBankResult({ mode: "run", results: [] });
await new Promise(r => setTimeout(r, 1700)); calls.pop();
w.ledgerBankResult({ mode: "app", results: [{ key: "cash:4", ok: false, msg: "You came back early.", stopped: true }] });
await new Promise(r => setTimeout(r, 1700));
assert(!calls.length || calls[calls.length - 1][0] !== "appRun", "nothing else opens after a stop");
assert(w.eval("banner").includes("Stopped, 1 not updated"), w.eval("banner"));
w.eval("S.cash=S.cash.filter(x=>x.id!==5)"); delete appSt["cash:5"]; w.eval("APP_ST=null");
ok("leaving an app partway stops the rest of Update all");

// accounts with a link that aren't on yet: one list to turn them on, one at a time
w.eval("S.cash.push({id:6,name:'Test Savings',amt:1,url:'example-cu.test'},{id:7,name:'Test Wallet 3',amt:1,url:'exampleapp://three'},{id:8,name:'Test Other',amt:1,url:'other-bank.test'});APP_ST=null");
w.openUpdateBalances();
assert(sheet().includes("Turn on 3 more with a link"), sheet());
w.openAutoSetupList();
assert(sheet().includes("Test Savings") && sheet().includes("Test Wallet 3") && sheet().includes("Test Other"));
w.eval("F.autoPick['cash:8']=false");
w.autoSetupPicked();
let c = calls.pop();
assert.deepStrictEqual([c[0], c[1]], ["setup", "cash:6"], "the site one is set up first");
w.ledgerBankResult({ mode: "setup", results: [{ key: "cash:6", ok: true, amount: 12 }] });
await new Promise(r => setTimeout(r, 1700));
assert.deepStrictEqual(calls.pop(), ["appOn", "cash:7", "exampleapp://three", "Test Wallet 3"], "then the app one");
w.ledgerBankResult({ mode: "app", results: [{ key: "cash:7", ok: false, msg: "Skipped" }] });
await new Promise(r => setTimeout(r, 1700));
assert(!calls.some(x => x[1] === "cash:8"), "unticked account left alone");
w.eval("S.cash=S.cash.filter(x=>x.id<6);APP_ST=null");
ok("turn on the rest from one list, sites first, then apps, skipping unticked ones");
w.ledgerBankResult({ mode: "app", results: [{ key: "cash:4", ok: false, msg: "The balance is hidden in Example Pay." }] });
assert(w.eval("banner").includes("Test Wallet: The balance is hidden"), w.eval("banner"));
assert(!/pick|Example Pay|exampleapp:\/\/home.*mode/i.test(JSON.stringify(JSON.parse(w.localStorage.getItem("ledger-v1")).cash.map(x => { const { url, ...r } = x; return r; }))));
ok("app reads update the balance and report problems; nothing about them is saved in Ledger's data");

w.openEdit("cash", 4);
w.appTurnOffOne();
assert.deepStrictEqual(calls.pop(), ["appOff", "cash:4"]);
assert(sheet().includes("Read the balance from Example Pay?"));
ok("turning the app reader off for an account");
console.log(`\n${n} passed`);
w.close(); process.exit(0);
})().catch(e => { console.error("FAIL", e); process.exit(1); });
