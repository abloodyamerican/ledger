// Tests budgets that follow accounts (made-up data only).
// Run: node tools/bank-test/test-budget-sync.js  (needs jsdom on NODE_PATH)
const fs = require("fs"), path = require("path"), assert = require("assert");
const { JSDOM } = require("jsdom");
const html = fs.readFileSync(path.join(__dirname, "../../app/src/main/assets/ledger.html"), "utf8");
const dom = new JSDOM(html, {
  url: "https://ledger.test/", runScripts: "dangerously", pretendToBeVisual: true,
  beforeParse(w) {
    w.localStorage.setItem("ledger-v1", JSON.stringify({
      cash: [{ id: 1, name: "Trip Fund", amt: 640, minKeep: 40 }, { id: 2, name: "Everyday", amt: 900 }],
      credit: [{ id: 3, name: "Health Card", debt: 700, limit: 1000, apr: 0 }, { id: 4, name: "Spare Card", debt: 100, limit: 500, apr: 0 }],
      misc: [{ id: 10, name: "Trips", budget: 50, spent: 0, acct: "" }, { id: 11, name: "Fun", budget: 100, spent: 20, acct: "" }],
      health: [{ id: 20, name: "Doctor", budget: 0, spent: 0, cat: "medical" }, { id: 21, name: "Dentist", budget: 0, spent: 0, cat: "dental" }],
      transport: []
    }));
    w.confirm = () => true; w.alert = () => {};
    w.Android = { notify() {}, setSchedule() {}, listBackups: () => "[]", autoBackup() {}, bankStatus: () => "{}" };
  }
});
const w = dom.window;
let n = 0; const ok = m => { n++; console.log("ok -", m); };
const S = () => w.eval("S");
const sheet = () => w.document.getElementById("sheetHost").innerHTML;
const cat = (k, id) => S()[k].find(x => x.id === id);

// Trips follows Trip Fund
w.openEdit("misc", 10);
assert(sheet().includes("Budget follows an account"));
w.syncToggle(true);
w.syncSetAt(0, "cash:1");
assert(sheet().includes("Main account") && sheet().includes("600.00"));
w.saveSheet();
assert.strictEqual(cat("misc", 10).budget, 600, "budget = balance minus keep-at-least");
ok("a budget follows a bank account");

// log a trip expense: comes out of the account, budget stays, left drops
w.expenseEntry("misc", 10);
assert.strictEqual(w.eval("F").payFrom, "cash:1");
w.eval("F.amt=150; F.name='Hotel'");
w.saveExpense();
assert.strictEqual(S().cash[0].amt, 490);
assert.strictEqual(cat("misc", 10).spent, 150);
assert.strictEqual(cat("misc", 10).budget, 600);
ok("spending comes out of the account and the budget holds");

// a deposit raises the budget
S().cash[0].amt = 690; w.render();
assert.strictEqual(cat("misc", 10).budget, 800);
ok("money added to the account raises the budget");

// totals count a synced category only by what it spent
const c = w.calc();
assert.strictEqual(Math.round(c.miscBudget * 100) / 100, 150 + 100);
ok("totals count synced budgets by what they spent");

// Doctor and Dentist share Health Card, with Spare Card as backup
for (const id of [20, 21]) {
  w.openEdit("health", id); w.syncToggle(true); w.syncSetAt(0, "credit:3"); w.syncAdd(); w.syncSetAt(1, "credit:4"); w.saveSheet();
}
assert.deepStrictEqual([...cat("health", 20).syncFrom], ["credit:3", "credit:4"]);
assert.strictEqual(cat("health", 20).budget, 300);
assert.strictEqual(cat("health", 21).budget, 300);
assert(w.document.body.innerHTML.includes("shared with Dentist"));
ok("several budgets share one card");

S().credit[0].debt = 1000; w.render();
assert.strictEqual(cat("health", 20).budget, 400, "backup takes over when the main card is full");
assert(w.document.body.innerHTML.includes("backup, main is empty"));
w.expenseEntry("health", 21);
assert.strictEqual(w.eval("F").payFrom, "credit:4");
w.closeSheet();
ok("the backup card takes over when the main one runs out");

// rollover: synced budgets don't carry overspending, unsynced ones still do
cat("misc", 11).spent = 130;   // Fun over by 30
cat("misc", 10).spent = 900;   // Trips spent past its account
w.eval("carryRollover(S,'2026-11')");
assert.strictEqual(cat("misc", 10).spent, 0);
assert.strictEqual((cat("misc", 10).carries || []).length, 0);
assert.strictEqual(cat("misc", 10).budget, 650, "new month starts at what's in the account");
assert.strictEqual(cat("misc", 11).carries.length, 1);
ok("rollover resets synced budgets to the account and skips carryover");

// turning sync off gives back a typed budget
w.openEdit("misc", 10); w.syncToggle(false);
assert(sheet().includes("Monthly budget"));
w.saveSheet();
S().cash[0].amt = 10; w.render();
assert.strictEqual(cat("misc", 10).budget, 650, "an unsynced budget no longer moves with the account");
ok("sync can be turned off");

// survives a reload
const saved = JSON.parse(w.localStorage.getItem("ledger-v1"));
assert.strictEqual(saved.health.find(x => x.id === 20).sync, true);
ok("saved and reloaded");

console.log(n + " passed");
w.close(); process.exit(0);
