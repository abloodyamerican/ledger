// Tests budget suggestions (Plan) and Rebalance (made-up data only).
// Run: node tools/bank-test/test-plan-rebalance.js  (needs jsdom on NODE_PATH)
const fs = require("fs"), path = require("path"), assert = require("assert");
const { JSDOM } = require("jsdom");
const html = fs.readFileSync(path.join(__dirname, "../../app/src/main/assets/ledger.html"), "utf8");
const mk = (d => d.getFullYear() + "-" + String(d.getMonth() + 1).padStart(2, "0"));
const ago = n => { const d = new Date(); d.setDate(15); d.setMonth(d.getMonth() - n); return mk(d); };
const snap = (key, cats) => ({ key, at: 1, how: "calendar", cats, bills: [], cash: 0, sav: 0, inv: 0, debt: 0, nw: 0, inc: { g: 0, n: 0, c: 0 } });
const dom = new JSDOM(html, {
  url: "https://ledger.test/", runScripts: "dangerously", pretendToBeVisual: true,
  beforeParse(w) {
    w.localStorage.setItem("ledger-v1", JSON.stringify({
      monthKey: ago(0),
      cash: [{ id: 1, name: "Everyday", amt: 900 }],
      credit: [],
      monthly: [
        { id: 50, name: "Rent", amt: 1000, due: 1 },
        { id: 51, name: "Test Card", amt: 150, minAmt: 50, debt: 2000, apr: 25, due: 10 }
      ],
      misc: [
        { id: 1, name: "Groceries", budget: 300, spent: 120 },
        { id: 3, name: "Fun", budget: 150, spent: 20 },
        { id: 4, name: "Gym", budget: 30, spent: 0 }
      ],
      health: [{ id: 2, name: "Medical", budget: 0, spent: 200 }],
      transport: [],
      history: [
        snap(ago(3), [{ k: "misc", id: 1, n: "Groceries", b: 300, s: 280, ci: 0 }, { k: "misc", id: 3, n: "Fun", b: 150, s: 40, ci: 0 }, { k: "misc", id: 4, n: "Gym", b: 30, s: 0, ci: 0 }, { k: "health", id: 2, n: "Medical", b: 0, s: 0, ci: 0 }]),
        snap(ago(2), [{ k: "misc", id: 1, n: "Groceries", b: 300, s: 310, ci: 0 }, { k: "misc", id: 3, n: "Fun", b: 150, s: 30, ci: 0 }, { k: "misc", id: 4, n: "Gym", b: 30, s: 0, ci: 0 }, { k: "health", id: 2, n: "Medical", b: 0, s: 0, ci: 0 }]),
        snap(ago(1), [{ k: "misc", id: 1, n: "Groceries", b: 300, s: 330, ci: 40 }, { k: "misc", id: 3, n: "Fun", b: 150, s: 50, ci: 0 }, { k: "misc", id: 4, n: "Gym", b: 30, s: 0, ci: 0 }, { k: "health", id: 2, n: "Medical", b: 0, s: 0, ci: 0 }])
      ]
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
const sug = (k, id) => w.suggestBudget(k, cat(k, id));

// suggestions
let s = sug("misc", 1);
assert.strictEqual(s.kind, "regular");
assert.strictEqual(s.avg, 293.33, "carry-ins taken out: (280+310+290)/3");
assert.strictEqual(s.amt, 295);
ok("regular spending suggests the 3-month average, carry-ins taken out");
s = sug("health", 2);
assert.strictEqual(s.kind, "occasional");
assert.strictEqual(s.amt, 50, "200 over 4 months = 50 a month");
ok("a $0 category that got spent on gets a set-aside amount");
assert.strictEqual(sug("misc", 4).kind, "idle");
ok("an unused budget is flagged idle");

// Plan: apply for next month, then the month rolls over
w.openPlanNext();
assert(sheet().includes("Plan your budget") && sheet().includes("Comes up now and then"));
w.planWhen("next");
w.planApply();
assert.strictEqual(cat("health", 2).nextBudget, 50);
assert.strictEqual(cat("health", 2).budget, 0, "this month untouched");
w.render();
assert(w.document.body.innerHTML.includes("Planned for"));
ok("plan for next month is stored and shown");
w.eval("carryRollover(S,liveCycleKey())");
assert.strictEqual(cat("health", 2).budget, 50);
assert.strictEqual(cat("health", 2).nextBudget, undefined);
ok("planned budgets take over at rollover");

// fresh state for Rebalance
w.eval(`S.health[0].budget=0; S.health[0].spent=200; S.misc[0].budget=300; S.misc[0].spent=120; S.misc[0].carries=[]; S.misc[1].spent=20; S.misc[1].carries=[]; S.misc[2].carries=[]; S.health[0].carries=[]; S.misc[1].budget=150; S.misc[2].budget=30;`);
let p = w.rbPlan();
assert.strictEqual(p.need, 200, "covers the 200 medical overspend");
const byName = nm => p.changes.filter(c => c.name === nm);
assert.strictEqual(byName("Fun")[0].to, 40, "Fun: usual 40, so 110 isn't needed");
assert.strictEqual(byName("Gym")[0].to, 0);
assert(byName("Rent").length === 0, "bills never cut");
assert.strictEqual(p.stillShort, 0);
const freed = p.changes.reduce((t, c) => t + (c.from - c.to), 0);
assert(Math.abs(freed - 200) < 0.02, "freed " + freed);
assert.strictEqual(byName("Groceries")[0].to, 240);
ok("history slack goes first, the rest is spread, bills untouched");

// protect Groceries: extra card payment drops instead
w.openRebalance();
assert(sheet().includes("Rebalance this month") && sheet().includes("Not needed, going by your history"));
w.rbProtect("misc:1", true);
p = w.eval("rbUI.plan");
assert(!p.changes.some(c => c.name === "Groceries"));
const card = p.changes.find(c => c.name === "Test Card");
assert(card && Math.abs(card.to - 90) < 0.02);
ok("protected categories are skipped; extra debt payment covers the rest");

// max cut rule + never use debt -> still short shows
w.rbRule("debt", "never");
p = w.eval("rbUI.plan");
assert(p.stillShort > 50 && sheet().includes("Still short"));
ok("rules change the plan and leftover shortfall is shown");

// apply with undo
w.rbRule("debt", "after"); w.rbProtect("misc:1", false);
w.rebalanceApply();
assert.strictEqual(cat("misc", 3).budget, 40);
assert(S().__undo);
w.rebalanceUndo();
assert.strictEqual(cat("misc", 3).budget, 150);
ok("apply and undo work");
assert.deepStrictEqual(JSON.parse(JSON.stringify(S().rbRules)).protect, []);

// with income: short month
const orig = w.calc; w.calc = () => ({ ...orig(), monthNetMin: 1700 });
p = w.rbPlan();
// cost: bills 1150 + cats max(300,120)+max(150,20)+30+200 = 1830 -> short 130 ; over 200 -> need 200
assert.strictEqual(p.gap, -130);
assert.strictEqual(p.need, 200);
w.rbRule("coverOver", false);
p = w.rbPlan();
assert.strictEqual(p.need, 130);
w.calc = () => ({ ...orig(), monthNetMin: 2500 });
w.rbRule("spare", "debt");
p = w.rbPlan();
assert.strictEqual(p.need, 0);
assert(p.changes.find(c => c.step === 4 && c.name === "Test Card"));
w.calc = orig;
ok("income math, cover-over rule, spare money rule");

// Analyze mentions mismatched budgets
w.analyzeBudget();
assert(sheet().includes("match how you&#39;ve been spending") || sheet().includes("match how you've been spending"));
ok("Analyze points to Plan");
console.log(n + " passed");
w.close(); process.exit(0);
