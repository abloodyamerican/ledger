// Checks Ledger's money math on the real ledger.html: payoff order, totals, Safe till payday,
// the month change and annual bills. Every name and number is made up. Needs only Node.
//   node tools/money-test/check.mjs           run everything
//   node tools/money-test/check.mjs payoff    run the checks with "payoff" in the name
import assert from "node:assert/strict";
import { openLedger } from "../paystub-test/reader.mjs";

const only = (process.argv[2] || "").toLowerCase();
let ran = 0, failed = 0;
const check = (name, fn) => {
  if (only && !name.toLowerCase().includes(only)) return;
  ran++;
  try { fn(); console.log("ok   " + name); }
  catch (e) { failed++; console.log("FAIL " + name + "\n     " + String(e.message).split("\n").slice(0, 8).join("\n     ")); }
};
const open = (data, today = "2026-12-10") => openLedger({ today, saved: { monthKey: today.slice(0, 7), settings: { ccPct: 30, dueDays: 3 }, ...data } });
const near = (a, b, m) => assert(Math.abs(a - b) < 0.011, `${m || "amount"}: got ${a}, wanted ${b}`);
const debts = () => ({
  credit: [{ id: 1, name: "Store Card", debt: 1500, limit: 2500, apr: 27, link: "s" }, { id: 2, name: "Bank Card", debt: 2000, limit: 5000, apr: 13, link: "b" }],
  monthly: [
    { id: 11, name: "Store Card Bill", debt: 1500, apr: 27, amt: 60, minAmt: 45, due: 5, link: "s" },
    { id: 12, name: "Bank Card Bill", debt: 2000, apr: 13, amt: 60, minAmt: 50, due: 8, link: "b" },
    { id: 13, name: "Student", debt: 900, apr: 4.5, amt: 100, minAmt: 30, due: 12 },
    { id: 14, name: "Medical", debt: 180, apr: 0, amt: 65, minAmt: 65, due: 15 },
    { id: 15, name: "Phone", debt: 1200, apr: 0, amt: 40, minAmt: 40, due: 20, noEarly: true }]
});
const job = (stubs = [], anchor = "2026-12-11") => ({ id: 1, name: "Example Co", type: "ft", freq: "biweekly", payAnchor: anchor, pct: 20, rates: [{ id: 1, name: "Base", rate: 20, hours: 0 }], stubs });
const stub = (payDate, o = {}) => ({ id: Date.parse(payDate), payDate, gross: 1600, net: 1280, earnings: [{ name: "Regular", cur: 1600, ytd: 40000 }], summary: { cur: {}, ytd: { net: 30000, gtw: 36000 } }, ...o });
const names = l => l.map(x => x.name);

// ---------- payoff ----------
check("payoff: highest rate first, 0% quick wins last, locked debts after everything", () => {
  const a = open(debts());
  assert.deepEqual(names(a.get("payoffOrder()")), ["Store Card", "Bank Card", "Student", "Medical", "Phone"]);
  a.run("setTab('debt')");
  const h = a.html("app");
  assert(h.includes("On schedule, leave alone"));
  assert(/Medical[\s\S]{0,300}quick win/.test(h), "the quick win is still marked");
  assert(!/Phone[\s\S]{0,300}quick win/.test(h.slice(h.indexOf("On schedule"))));
});
check("payoff: rate beats a bigger balance that costs more a month", () => {
  const a = open({ credit: [{ id: 1, name: "Small Hot Card", debt: 1200, limit: 2500, apr: 29 }], monthly: [{ id: 2, name: "Car Loan", debt: 9000, apr: 8, amt: 250, due: 5 }] });
  assert.equal(a.get("payoffOrder()")[0].name, "Small Hot Card");
});
check("payoff: other goals", () => {
  const a = open(debts());
  assert.deepEqual(names(a.get("payoffOrder('small')")).slice(0, 2), ["Medical", "Student"]);
  // over 30%: Store Card needs 750, Bank Card needs 500
  assert.deepEqual(names(a.get("payoffOrder('score')")).slice(0, 2), ["Bank Card", "Store Card"]);
  near(a.get("overTarget(payoffOrder()[0])"), 750);
  a.run("S.credit[1].noScore=true");
  assert.equal(a.get("payoffOrder('score')")[0].name, "Store Card");
});
check("payoff: the plan's interest and dates match a month-by-month run", () => {
  const a = open(debts());
  const p = a.get("payoffPlan('interest',200)");
  // same five debts worked out separately, one month at a time
  const d = [[1500, 27, 60], [2000, 13, 60], [900, 4.5, 100], [180, 0, 65], [1200, 0, 40, 1]].map(([b, r, pay, lock]) => ({ b, r, pay, lock }));
  let interest = 0, n = 0;
  while (d.some(x => x.b > 0.005)) {
    n++; let pot = 325 + 200;
    for (const x of d) { const i = x.b * x.r / 1200; interest += i; x.b += i; }
    for (const x of d) { const q = Math.min(x.pay, x.b); x.b -= q; pot -= q; }
    for (const x of d) { if (x.lock) continue; const q = Math.min(pot, x.b); x.b -= q; pot -= q; } // already in rate order
  }
  near(p.interest, Math.round(interest * 100) / 100, "interest"); assert.equal(p.months, n);
  assert(a.get("payoffPlan('small',200).interest") > p.interest && a.get("payoffPlan('score',200).interest") >= p.interest);
  assert.equal(p.done["monthly:15"], 30, "the locked phone runs its own 30 months");
});
check("payoff: more extra means less interest, on every goal", () => {
  const a = open(debts());
  for (const g of ["interest", "score", "small"]) for (const x of [0, 75, 1000]) {
    const p = a.get(`payoffPlan('${g}',${x})`); assert(p.months > 0 && p.interest >= 0, g + x);
  }
  assert(a.get("payoffPlan('interest',1000).interest") < a.get("payoffPlan('interest',0).interest"));
});
check("payoff: a payment under the interest never finishes, and nothing hangs", () => {
  const a = open({ monthly: [{ id: 1, name: "Loan", debt: 5000, apr: 30, amt: 50, due: 5 }] });
  assert.equal(a.get("payoffPlan('interest',0).months"), null); a.run("setTab('debt')");
  const b = open({ credit: [{ id: 1, name: "Card", debt: 100, limit: 500, apr: 20 }] });
  assert.equal(b.get("payoffPlan('interest',0)"), null); b.run("setTab('debt')");
  assert(b.html("app").includes("No payment set"));
});
check("payoff: the recommended payment stays put and finishes in 24 months", () => {
  const a = open({ monthly: [{ id: 1, name: "Loan", debt: 2400, apr: 24, minAmt: 25, due: 5 }] });
  assert.equal(a.get("payAmt(S.monthly[0])"), 127);
  let n = 0;
  while (a.get("S.monthly[0].debt") > 0.005 && n < 60) {
    const debt = a.get("S.monthly[0].debt"), owed = debt * 1.02, pay = a.get("payAmt(S.monthly[0])"); n++;
    a.run(`S.monthly[0].debt=${Math.max(0, Math.round((owed - pay) * 100) / 100)};persist()`);
  }
  assert.equal(n, 24);
  a.run("S.monthly[0].debt=5000;persist()");
  assert.equal(a.get("payAmt(S.monthly[0])"), a.get("targetPay(5000,24)"), "worked out again when the balance goes up");
});
check("payoff: don't pay early keeps the normal payment", () => {
  const a = open({ monthly: [{ id: 1, name: "Phone", debt: 1200, apr: 0, minAmt: 33.34, due: 5 }] });
  assert.equal(a.get("recommendPay(S.monthly[0])"), 50);
  a.run("openEdit('monthly',1);fSetBool('noEarly',true);saveSheet()");
  near(a.get("recommendPay(S.monthly[0])"), 33.34);
});
check("payoff: interest counts the last payment as what's left", () => {
  const a = open({});
  near(a.get("totalInterest(1200,27,300)"), 72.18); assert.equal(a.get("totalInterest(180,0,65)"), 0);
  assert.equal(a.get("payoffMonths(120,0,40)"), 3);
});
check("payoff: a linked card and bill share one rate, 0% included", () => {
  const a = open(debts());
  a.run("openEdit('credit',1);F.apr=29;saveSheet()"); assert.deepEqual(a.get("[S.credit[0].apr,S.monthly[0].apr]"), [29, 29]);
  a.run("openEdit('monthly',11);F.apr=0;saveSheet()"); assert.deepEqual(a.get("[S.credit[0].apr,S.monthly[0].apr]"), [0, 0]);
  a.run("openEdit('monthly',11);F.noEarly=true;saveSheet()"); assert.equal(a.get("S.credit[0].noEarly"), true);
  a.run("openEdit('credit',1);F.noEarly=false;saveSheet()"); assert.equal(a.get("S.monthly[0].noEarly"), false);
  const b = open({ credit: [{ id: 1, name: "Card", debt: 1000, limit: 2000, apr: 0, link: "x" }], monthly: [{ id: 2, name: "Card Bill", debt: 1000, apr: 24, amt: 50, due: 5, link: "x" }] });
  b.run("setTab('debt')"); assert(b.html("app").includes("24% APR") && b.html("app").includes("$20.00"));
});
check("payoff: Debt, Analyze and Rebalance agree, and spare money never overpays", () => {
  const a = open({ ...debts(), jobs: [job()], rbRules: { spare: "debt" } });
  a.run("analyzeBudget()"); assert(a.html("sheetHost").includes("Extra dollars go on Store Card"));
  const p = a.get("rbPlan()"), up = p.changes.filter(c => c.step === 4);
  assert.equal(up[0].name, "Store Card Bill"); assert(!up.some(c => c.name === "Phone"));
  for (const c of up) { const d = a.get(`debtList().find(x=>x.billId===${c.id})`); assert(c.to <= d.debt * (1 + d.apr / 1200) + 0.01, c.name); }
  a.run("openRebalance();rebalanceApply()");
  assert.equal(a.get("S.monthly[0].amt"), 60, "the usual payment is untouched"); assert.equal(a.get("S.monthly[0].schedAmt"), up[0].to);
});

// ---------- totals ----------
check("totals: an account on Accounts and Investments counts once", () => {
  const a = open({ cash: [{ id: 1, name: "High Yield", amt: 1000, savings: true, link: "hy" }, { id: 2, name: "Checking", amt: 300 }], invest: [{ id: 3, name: "High Yield", amt: 1000, link: "hy" }, { id: 4, name: "Index Fund", amt: 500 }] });
  near(a.get("calc().netWorth"), 1800); near(a.get("monthRows()[0].nw"), 1800); near(a.get("calc().cashTotal"), 1300);
});
check("totals: two unlinked entries that look the same are asked about, never merged alone", () => {
  const a = open({ cash: [{ id: 1, name: "Example Gold Savings", amt: 812.34, savings: true }], invest: [{ id: 2, name: "Example Gold", amt: 812.34 }, { id: 3, name: "Other Fund", amt: 812.34 }] });
  near(a.get("calc().netWorth"), 812.34 * 3); assert.equal(a.get("twinAccounts().length"), 1);
  a.run("twinAnswer(1,2,true)"); near(a.get("calc().netWorth"), 812.34 * 2); assert.equal(a.get("twinAccounts().length"), 0);
  a.run("doUndo();twinAnswer(1,2,false)"); near(a.get("calc().netWorth"), 812.34 * 3); assert.equal(a.get("twinAccounts().length"), 0);
});
check("totals: a debt whose sync key matches nothing still counts", () => {
  const a = open({ cash: [{ id: 9, name: "Checking", amt: 5000 }], ...debts() });
  near(a.get("calc().totalDebt"), 5780); near(a.get("calc().netWorth"), -780);
  a.run("openEdit('credit',1);delSheet()"); near(a.get("calc().totalDebt"), 5780, "after deleting the card");
  assert.equal(a.get("debtList().length"), 5);
});
check("totals: the snapshot lists each debt once", () => {
  const t = open(debts()).get("snapshotData()");
  near(t.totals.creditCardDebt + t.totals.loans, t.totals.totalDebt); near(t.totals.loans, 2280); assert.deepEqual(names(t.loans), ["Student", "Medical", "Phone"]);
});
check("totals: year to date starts over in January, and gross is full gross", () => {
  const s = [stub("2026-12-25")];
  near(open({ jobs: [job(s)] }, "2026-12-26").get("calc().ytdGrossTot"), 40000);
  const c = open({ jobs: [job(s)] }, "2027-01-02").get("(()=>{const c=calc();return {y:c.yearNetMin,n:c.ytdNetTot,g:c.ytdGrossTot}})()");
  assert.equal(c.n, 0); assert.equal(c.g, 0); assert(c.y < 1280 * 26 + 1 && c.y > 1280 * 25);
});
check("totals: a paycheck with its stub in isn't estimated again", () => {
  near(open({ jobs: [job([])] }, "2026-12-24").get("calc().monthNetMin"), 1280);
  near(open({ jobs: [job([stub("2026-12-25")])] }, "2026-12-24").get("calc().monthNetMin"), 1280);
  near(open({ jobs: [job([stub("2026-12-23")])] }, "2026-12-24").get("calc().monthNetMin"), 1280, "early deposit date");
  near(open({ jobs: [job([stub("2026-12-11")])] }, "2026-12-24").get("calc().monthNetMin"), 2560, "last check plus the next");
});

check("totals: an archived job counts for what it paid this year, then stops", () => {
  const old = { ...job([stub("2026-12-04")]), id: 2, name: "Old Co", archived: true }, now = job([stub("2026-12-11", { summary: { cur: {}, ytd: { net: 5000 } }, earnings: [{ name: "Regular", cur: 1600, ytd: 7000 }] })]);
  const sums = "(()=>{const c=calc();return [c.ytdNetTot,c.ytdGrossTot,c.yearNetMin,c.yearNetMax,c.monthNetMin,c.monthGrossMin]})()";
  const alone = open({ jobs: [now] }, "2026-12-12").get(sums), a = open({ jobs: [now, old] }, "2026-12-12"), both = a.get(sums);
  [30000, 40000, 30000, 30000, 1280, 1600].forEach((x, i) => near(both[i] - alone[i], x, "sum " + i)); // real pay only, no checks to come
  a.run("setTab('budget');setPayTab('est')"); assert(/Old Co[^<]*archived, earned in 2026/.test(a.html("app")));
  a.run("openArchived()"); assert(a.html("sheetHost").includes("$30,000.00 take-home counts toward 2026, until Dec 31"));
  assert.equal(a.get("soonestPayday().job.id"), 1, "no payday from a job you left");
  // the plan for next month and a usual month leave the old job's pay out
  a.run("openPlanNext();planUI.when='next'"); const next = a.get("planTotalsHTML()"); a.run("planUI.when='now'"); assert.notEqual(next, a.get("planTotalsHTML()"));
  near(a.get("aiSnapshot().incomeLeanMonth"), alone[4]);
  // new year: gone, with nothing to do by hand
  const y = open({ jobs: [now, old] }, "2027-01-02"), y1 = open({ jobs: [now] }, "2027-01-02"); assert.deepEqual(y.get(sums), y1.get(sums)); assert.equal(y.get("calc().pastJobs.length"), 0);
  y.run("openArchived()"); assert(y.html("sheetHost").includes("No 2027 stubs"));
  // archiving moves a job from estimate to real pay, and unarchiving puts it back, never both
  const b = open({ jobs: [now] }, "2026-12-12"); b.run("archiveJob(1,true)"); near(b.get("calc().yearNetMin"), 5000); b.run("archiveJob(1,false)"); near(b.get("calc().yearNetMin"), alone[2]);
});
check("totals: a last check entered after archiving counts", () => {
  const a = open({ jobs: [{ ...job([stub("2026-12-04")]), archived: true }] }, "2026-12-20");
  a.run(`S.jobs[0].stubs.unshift(${JSON.stringify(stub("2026-12-18", { summary: { cur: {}, ytd: { net: 31280 } } }))})`);
  near(a.get("calc().ytdNetTot"), 31280); near(a.get("calc().monthNetMin"), 2560);
  a.run("setTab('budget');setPayTab('est')"); assert(!a.html("app").includes("Add a job under the Jobs tab"));
  a.run("openArchived();closeSheet();openStub(1)"); assert(a.html("sheetHost").includes("Example Co") || a.html("sheetHost").length > 500);
});

// ---------- safe till payday ----------
const budgets = { cash: [{ id: 1, name: "Checking", amt: 1000, minKeep: 100 }, { id: 2, name: "Trip Fund", amt: 500 }, { id: 3, name: "Savings", amt: 900, savings: true }],
  misc: [{ id: 7, name: "Food", budget: 300, spent: 400 }, { id: 8, name: "Trips", budget: 0, spent: 0, sync: true, syncFrom: ["cash:2", "cash:1"] }], transport: [{ id: 9, name: "Gas", budget: 80, spent: 20 }] };
check("safe: set-aside accounts and leftover budgets come out", () => {
  const c = open({ ...budgets, jobs: [job([], "2026-12-18")] }).get("(()=>{const c=calc();return {s:c.afterBills,a:c.setAsideTotal,m:c.miscLeft,t:c.totalToSpend}})()");
  near(c.t, 1400); near(c.a, 500); near(c.m, 60, "gas still needed even though food is over"); near(c.s, 840);
});
check("safe: an everyday account a budget follows isn't set aside", () => {
  const a = open({ cash: [{ id: 1, name: "Checking", amt: 1000 }], monthly: [{ id: 3, name: "Rent", amt: 700, due: 1, paid: true, acct: "Checking" }], misc: [{ id: 8, name: "Food", budget: 0, spent: 0, sync: true, syncFrom: ["cash:1"] }], jobs: [job([], "2026-12-18")] });
  near(a.get("calc().afterBills"), 1000);
});
check("safe: on payday, or once the stub is in, it looks to the next paycheck", () => {
  const d = { cash: [{ id: 1, name: "Checking", amt: 1400 }], monthly: [{ id: 3, name: "Vet", amt: 90, due: 26 }, { id: 4, name: "Rent", amt: 700, due: 1, paid: true }] };
  const g = "(()=>{const c=calc();return [c.dueBeforeTotal,c.afterBills]})()";
  assert.deepEqual(open({ ...d, jobs: [job()] }, "2026-12-24").get(g), [0, 1400], "payday is tomorrow");
  assert.deepEqual(open({ ...d, jobs: [job()] }, "2026-12-25").get(g), [790, 610], "payday is today");
  assert.deepEqual(open({ ...d, jobs: [job([stub("2026-12-25")])] }, "2026-12-24").get(g), [790, 610], "paid early");
  const a = open({ ...d, jobs: [job()] }, "2026-12-25"); assert(a.html("app").includes("Safe Till Jan 8"));
});
check("safe: annual bills due before payday count, optional and undated ones don't", () => {
  const annual = [{ id: 1, name: "Car Tax", amt: 240, date: "2027-01-05" }, { id: 2, name: "Extra Storage", amt: 100, date: "2027-01-04", optional: true }, { id: 3, name: "Club", amt: 60, date: "" }];
  const a = open({ cash: [{ id: 1, name: "Checking", amt: 1000 }], annual, jobs: [job([], "2026-12-26")] }, "2026-12-27");
  assert.deepEqual(names(a.get("calc().dueList")), ["Car Tax"]); near(a.get("calc().afterBills"), 760);
});
check("safe: a bill can fall due twice before payday, and a scheduled date is used", () => {
  const a = open({ cash: [{ id: 1, name: "Checking", amt: 1000 }], monthly: [{ id: 3, name: "Power", amt: 80, due: 2 }], jobs: [job([], "2027-01-08")] }, "2026-12-30");
  near(a.get("calc().dueBeforeTotal"), 160);
  const b = open({ cash: [{ id: 1, name: "Checking", amt: 1000 }], monthly: [{ id: 3, name: "Card", amt: 50, due: 28, schedAmt: 200, schedDate: "2026-12-12" }], jobs: [job([], "2026-12-18")] });
  near(b.get("calc().dueBeforeTotal"), 200); assert(b.get("activeAlerts").some(x => x.body.includes("due the 12th")));
});

// ---------- month change ----------
const dec = () => ({ cash: [{ id: 1, name: "Checking", amt: 2000 }], monthly: [{ id: 3, name: "Rent", amt: 700, due: 1, paid: true }, { id: 4, name: "Electric", amt: 90, due: 28, paid: false }, { id: 5, name: "Water", amt: 40, due: 20, paid: false, paidPart: 15 }], misc: [{ id: 7, name: "Food", budget: 300, spent: 290 }] });
check("month: unpaid bills are kept as late, not dropped", () => {
  const a = openLedger({ today: "2027-01-02", saved: { monthKey: "2026-12", ...dec() } });
  assert.deepEqual(a.get("S.late.map(x=>[x.name,x.amt,x.from,x.due])"), [["Electric", 90, "2026-12", "2026-12-28"], ["Water", 25, "2026-12", "2026-12-20"]]);
  assert(a.html("sheetHost").includes("Still owe it")); near(a.get("calc().lateTotal"), 115);
  assert(a.get("calc().dueList").filter(x => x.late).length >= 2); assert(a.get("activeAlerts").some(x => x.body.includes("Electric")));
  const [e, w] = a.get("S.late.map(x=>x.id)");
  a.run(`lateAnswer(${e},'owe')`); assert.equal(a.get("S.late.length"), 2);
  a.run(`lateAnswer(${w},'paid')`); assert.equal(a.get("S.late.length"), 1);
  assert.equal(a.get("S.history[0].bills.find(b=>b.n==='Water').p"), true, "history shows it paid");
  a.run("render()"); a.run("setTab('monthly')"); assert(a.html("app").includes("Unpaid from an earlier month"));
  a.run(`openLateAsk(true);lateAnswer(${e},'skip')`); assert.equal(a.get("S.late.length"), 0); assert.equal(a.html("sheetHost"), "");
  a.run("doUndo()"); assert.equal(a.get("S.late.length"), 1, "undo brings it back");
});
check("month: changes while the app stays open", () => {
  const a = open(dec(), "2026-12-31"); a.setNow("2027-01-02");
  assert.equal(a.get("monthTick()"), true);
  assert.deepEqual(a.get("S.monthly.map(b=>b.paid)"), [false, false, false]); assert.equal(a.get("S.misc[0].spent"), 0);
  assert.equal(a.get("S.history.length"), 1); assert.equal(a.get("S.late.length"), 2);
  a.run("closeSheet();S.monthly[0].paid=true;S.misc[0].spent=60;persist()"); assert.equal(a.get("monthTick()"), false);
  const b = openLedger({ today: "2027-01-03", saved: a.saved() });
  assert.equal(b.get("S.monthly[0].paid"), true, "January's tick survives a restart"); assert.equal(b.get("S.misc[0].spent"), 60);
});
check("month: waits while something is being typed", () => {
  const a = open(dec(), "2026-12-31"); a.run("closeSheet();openEdit('cash',1)"); a.setNow("2027-01-01");
  assert.equal(a.get("monthTick()"), false); a.run("closeSheet()"); assert.equal(a.get("monthTick()"), true);
});
check("month: the clock stepping back doesn't close the month again", () => {
  const d = dec(); d.monthly[0].paid = true; d.misc[0].spent = 45;
  const a = openLedger({ today: "2026-12-31", saved: { monthKey: "2027-01", ...d } });
  assert.equal(a.get("S.monthly[0].paid"), true); assert.equal(a.get("S.misc[0].spent"), 45); assert.equal(a.get("S.late.length"), 0);
  const b = openLedger({ today: "2027-01-01", saved: a.saved() });
  assert.equal(b.get("S.monthly[0].paid"), true); assert.equal(b.get("S.misc[0].spent"), 45);
});
check("month: closing at start-up saves the record even when a linked bill has no rate", () => {
  const a = openLedger({ today: "2027-01-02", saved: { monthKey: "2026-12", credit: [{ id: 1, name: "Card", debt: 500, limit: 900, apr: 0, link: "k" }], monthly: [{ id: 2, name: "Card Bill", debt: 500, apr: 0, minAmt: 25, due: 5, link: "k" }] } });
  assert.equal(a.get("S.history.length"), 1); assert.equal(a.get("S.late.length"), 1);
});
check("month: rebalance cuts last one month unless kept", () => {
  const d = { misc: [{ id: 7, name: "Food", budget: 300, spent: 380 }, { id: 8, name: "Fun", budget: 200, spent: 20 }], jobs: [job()] };
  const a = open(d); a.run("openRebalance();rebalanceApply()"); const cut = a.get("S.misc[1].budget"); assert(cut < 200);
  a.run("advanceMonth()"); assert.equal(a.get("S.misc[1].budget"), 200); assert.equal(a.get("S.misc[1].baseBudget"), null);
  const b = open(d); b.run("openRebalance();rbUI.keep=true;rebalanceApply();advanceMonth()"); assert.equal(b.get("S.misc[1].budget"), cut);
});
check("month: overspending carried in counts in the month it happened", () => {
  const a = openLedger({ today: "2027-01-10", saved: { monthKey: "2026-12", misc: [{ id: 7, name: "Food", budget: 300, spent: 400 }] } });
  a.run("S.misc[0].spent+=250;persist()"); assert.deepEqual(a.get("monthRows().map(rowSpent)"), [400, 250]);
});
check("month: autopay can also move the money", () => {
  const d = { cash: [{ id: 1, name: "Checking", amt: 500 }], monthly: [{ id: 3, name: "Medical", debt: 180, apr: 0, amt: 65, due: 5, autopay: true, acct: "Checking" }] };
  const a = open(d); assert(a.html("sheetHost").includes("Yes, and update balances")); a.run("apAnswer('monthly',3,'yes')"); assert.deepEqual(a.get("[S.monthly[0].paid,S.monthly[0].debt,S.cash[0].amt]"), [true, 180, 500]);
  const b = open(d); b.run("apAnswer('monthly',3,'move')"); assert.deepEqual(b.get("[S.monthly[0].paid,S.monthly[0].debt,S.cash[0].amt]"), [true, 115, 435]);
});
check("month: paying more than a loan owes asks first; a card matched by name goes down", () => {
  const a = open({ cash: [{ id: 1, name: "Checking", amt: 500 }], credit: [{ id: 2, name: "Store Card", debt: 400, limit: 900, apr: 20 }], monthly: [{ id: 3, name: "Loan", amt: 80, due: 5, debt: 50 }, { id: 4, name: "Store Card", amt: 80, due: 5 }] });
  a.run("payBillEntry('monthly',3);F.from='cash:1';savePayBill()"); assert(a.confirms.some(m => m.includes("only owes $50.00"))); assert.equal(a.get("S.monthly[0].debt"), 0);
  a.run("payBillEntry('monthly',4);F.from='cash:1';savePayBill()"); assert.equal(a.get("S.credit[0].debt"), 320); assert.equal(a.get("S.monthly[1].paid"), true);
});

// ---------- annual bills ----------
const annual = () => [{ id: 1, name: "Insurance", amt: 600, date: "2026-03-01", paid: true, recur: true }, { id: 2, name: "Registration", amt: 40, date: "2026-12-29", recur: true }, { id: 3, name: "Club", amt: 60, date: "" }, { id: 4, name: "Extra Storage", amt: 100, date: "2026-06-01", optional: true }];
check("annual: no date counts every year, never shows a due date, never drops off", () => {
  const a = open({ annual: annual() }); a.run("setTab('annual')"); const h = a.html("app");
  near(a.get("calc().aTotal"), 700); near(a.get("calc().aLeft"), 100);
  assert(h.includes("No set date") && !h.includes("Invalid Date"));
  assert(!a.get("activeAlerts").some(x => x.body.includes("Club"))); assert(!a.get("buildSchedule()").some(x => x.b.includes("Club")));
  a.run("togglePaid('annual',3)"); near(a.get("calc().aLeft"), 40);
  const b = openLedger({ today: "2027-01-02", saved: a.saved() });
  assert.deepEqual(b.get("(()=>{const x=S.annual.find(b=>b.id===3);return [x.paid,x.date,x.lastPaid]})()"), [false, "", "2026-12-10"], "back next year");
});
check("annual: optional ones get their own total and stay out of what's owed", () => {
  const a = open({ annual: [...annual(), { id: 5, name: "Magazine", amt: 20, date: "2026-12-15", optional: true }] }); a.run("setTab('annual')");
  near(a.get("calc().aOpt"), 120); assert(a.html("app").includes("Optional · $120.00 a year"));
  assert.deepEqual(a.get("S.monthly.map(b=>b.name)"), ["Registration"], "optional isn't copied to this month's bills"); near(a.get("calc().dueThisMonth"), 40);
  a.run("togglePaid('annual',5)"); near(a.get("calc().aTotal"), 700);
});
check("annual: the form can clear and bring back a date", () => {
  const a = open({ annual: annual() });
  a.run("openEdit('annual',2);annualNoDate(true);fSetBool('optional',true);saveSheet()");
  assert.deepEqual(a.get("[S.annual[1].date,S.annual[1].optional,S.annual[1].amt,S.monthly.length]"), ["", true, 40, 0]);
  a.run("openEdit('annual',2);annualNoDate(false);fSetBool('optional',false);saveSheet()");
  assert.deepEqual(a.get("[S.annual[1].date,S.monthly.length]"), ["2026-12-29", 1]);
  a.run("payBillEntry('annual',3)"); assert(a.html("sheetHost").includes("No set date"));
});
check("annual: this month's copy follows an edit", () => {
  const a = open({ annual: annual() });
  a.run("openEdit('annual',2);F.amt=55;F.date='2026-12-30';saveSheet()"); assert.deepEqual(a.get("S.monthly.map(b=>[b.amt,b.due])"), [[55, 30]]);
  a.run("openEdit('annual',2);F.date='2027-02-10';saveSheet()"); assert.equal(a.get("S.monthly.length"), 0);
});

// ---------- investments ----------
check("invest: added from the + button, in net worth, never spendable", () => {
  const a = open({ cash: [{ id: 1, name: "Checking", amt: 300 }] });
  a.run("addPick('account')"); assert(a.html("sheetHost").includes("Investment account"));
  a.run("closeSheet();openEdit('invest',null)"); assert(a.html("sheetHost").includes("Current value"));
  a.run("F.name='Income Portfolio';F.amt=250;saveSheet();setTab('invest')");
  near(a.get("calc().netWorth"), 550); near(a.get("calc().afterBills"), 300); near(a.get("calc().totalToSpend"), 300);
  assert(a.html("app").includes("Income Portfolio") && !a.html("app").includes("NaN") && !a.html("app").includes("% of"));
});
check("invest: a bank entry can be moved over, once nothing depends on it", () => {
  const a = open({ cash: [{ id: 1, name: "Checking", amt: 300 }, { id: 2, name: "Income Portfolio", amt: 250, savings: true }, { id: 3, name: "Trip Fund", amt: 90 }], misc: [{ id: 8, name: "Trips", budget: 0, spent: 0, sync: true, syncFrom: ["cash:3"] }] });
  a.run("openEdit('cash',2);cashToInvest()"); assert.deepEqual(a.get("[S.cash.length,S.invest.map(v=>[v.name,v.amt])]"), [2, [["Income Portfolio", 250]]]); near(a.get("calc().netWorth"), 640);
  a.run("openEdit('cash',3);cashToInvest()"); assert.equal(a.get("S.cash.length"), 2); assert(a.alerts.some(m => m.includes("Trips")));
});

// ---------- your data ----------
check("data: opening this version changes no entry, only adds its own fields", () => {
  const d = { ...debts(), annual: annual().slice(1), cash: budgets.cash, misc: [{ id: 7, name: "Food", budget: 300, spent: 100 }], invest: [{ id: 6, name: "Fund", amt: 10, goal: 1000, apy: 0 }] };
  const now = open(d).saved();
  for (const k of ["credit", "monthly", "annual", "cash", "misc", "invest"]) for (const was of d[k]) {
    const is = now[k].find(x => x.id === was.id); assert(is, k + " " + was.name + " is gone");
    for (const f of Object.keys(was)) assert.deepEqual(is[f], was[f], `${k} ${was.name} ${f}`);
  }
});
check("data: every tab and sheet draws without NaN, undefined or Invalid Date", () => {
  const a = open({ ...debts(), ...budgets, annual: annual(), jobs: [job([stub("2026-12-11")])], invest: [{ id: 6, name: "Fund", amt: 10 }], late: [{ id: 5, bill: 3, name: "Old", amt: 9, from: "2026-11", due: "" }], history: [{ key: "2026-11", at: 1, how: "calendar", cats: [], bills: [], cash: 1, sav: 0, inv: 0, debt: 0, nw: 1, inc: { g: 0, n: 0, c: 0 } }] });
  const bad = /NaN|undefined|Invalid Date|\[object/, look = (id, what) => { const m = bad.exec(a.html(id)); assert(!m, what + ": " + a.html(id).slice(Math.max(0, (m?.index || 0) - 80), (m?.index || 0) + 30)); };
  for (const t of ["budget", "monthly", "annual", "debt", "invest", "accounts"]) { a.run(`setTab('${t}')`); look("app", t); }
  for (const g of ["interest", "score", "small"]) { a.run(`setTab('debt');setPayoff('goal','${g}');setPayoff('extra','150')`); look("app", "debt " + g); }
  for (const s of ["safeInfo()", "openRebalance()", "analyzeBudget()", "openPlanNext()", "openPastMonths()", "openPastMonths('2026-11')", "openSpendChart()", "openUpdateBalances()", "openLateAsk(true)", "openEdit('annual',3)", "openEdit('monthly',11)", "openEdit('credit',1)", "openEdit('invest',6)", "openEdit('cash',1)", "openEdit('invest',null)", "openEdit('annual',null)", "openAddMenu()", "openSnapshot()"]) { a.run("closeSheet();" + s); look("sheetHost", s); }
});

// ---------- extra this month ----------
const month = () => ({ cash: [{ id: 1, name: "Checking", amt: 2000, minKeep: 100 }, { id: 2, name: "Rainy Day", amt: 5000, savings: true }], misc: [{ id: 8, name: "Food", budget: 300, spent: 100 }], credit: [{ id: 5, name: "Store Card", debt: 1500, limit: 2500, apr: 27 }], invest: [{ id: 6, name: "Fund", amt: 10 }] });
const rent = { id: 3, name: "Rent", amt: 700, due: 1, paid: true }, power = { id: 4, name: "Power", amt: 80, due: 20 };
check("extra: cash you have now, less everything it has to cover", () => {
  // Dec 12, paid the 11th, next check the 25th: 2000 - 100 kept - 200 food - 80 power
  const a = open({ ...month(), monthly: [rent, power], jobs: [job([stub("2026-12-11")])] }, "2026-12-12"), x = a.get("extraCash(calc())");
  near(x.now, 1620); near(x.income, 1280); assert.equal(x.checks.length, 1);
  near(x.month, 1620 + 1280 - 700, "January rent comes out before the Jan 8 check"); near(x.amt, 1620);
  near(x.now, a.get("calc().afterBills"), "same as Safe till payday");
});
check("extra: never more than the month can spare, and never below zero", () => {
  const big = { ...rent, amt: 2500 }, j = [job([stub("2026-12-11")])];
  const x = open({ ...month(), monthly: [big, power], jobs: j }, "2026-12-12").get("extraCash(calc())"); near(x.month, 400); near(x.amt, 400);
  const a = open({ ...month(), monthly: [{ ...rent, amt: 4000 }, power], jobs: j }, "2026-12-12"); assert.equal(a.get("extraCash(calc()).amt"), 0);
  a.run("setTab('invest')"); assert(a.html("app").includes("$1,100.00 more than you have"));
});
check("extra: late bills, bills with no due day and archived jobs", () => {
  const d = { ...month(), monthly: [rent, power, { id: 9, name: "Loose", amt: 50 }], late: [{ id: 5, bill: 3, name: "Old", amt: 30, from: "2026-11", due: "" }] }, now = job([stub("2026-12-11")]);
  near(open({ ...d, jobs: [now] }, "2026-12-12").get("extraCash(calc()).now"), 1540);
  const left = { ...job([stub("2026-12-04")]), id: 2, archived: true };
  near(open({ ...d, jobs: [now, left] }, "2026-12-12").get("extraCash(calc()).income"), 1280, "no more checks from a job you left");
  near(open({ ...d, jobs: [] }, "2026-12-12").get("extraCash(calc()).now"), 1540, "no job: bills to the end of the month");
});
check("extra: a check that's in isn't counted as coming too", () => {
  const d = { ...month(), monthly: [rent, power] }, f = (stubs, day) => open({ ...d, jobs: [job(stubs)] }, day).get("extraCash(calc())");
  near(f([stub("2026-12-11"), stub("2026-12-23")], "2026-12-24").income, 0, "early deposit with its stub in");
  near(f([stub("2026-12-11")], "2026-12-25").income, 0, "payday itself"); near(f([stub("2026-12-11")], "2026-12-24").income, 1280);
});
check("extra: shown on Debt and Investments, and fills the plan", () => {
  const a = open({ ...month(), monthly: [rent, power], jobs: [job([stub("2026-12-11")])] }, "2026-12-12");
  a.run("setTab('invest')"); assert(/Extra you have this month[\s\S]{0,200}\$1,620\.00/.test(a.html("app"))); assert(a.html("app").includes("once your Dec 25 check is in"));
  a.run("setTab('debt')"); assert(/Extra you have this month[\s\S]{0,200}\$1,620\.00/.test(a.html("app"))); assert(a.html("app").includes("setPayoff('extra',1620)"));
  a.run("setPayoff('extra',1620)"); assert(!a.html("app").includes("Use $1,620")); a.run("setPayoff('extra',1700)"); assert(a.html("app").includes("$80.00 more than you have right now"));
  for (const s of ["name", "section"]) { a.run(`setDebtSort('${s}')`); assert.equal(a.html("app").split("Extra you have this month").length, 2, s); }
  a.run("extraInfo()"); assert(!/NaN|undefined|Invalid Date/.test(a.html("sheetHost"))); assert(a.html("sheetHost").includes("$2,200.00"));
});

// ---------- recurring deposits ----------
const rec = (o = {}) => ({ id: 70, from: "cash:1", to: "invest:6", amt: 25, freq: "weekly", date: "2026-12-14", done: "2026-12-11", ...o });
const paid = (a, o) => open({ ...month(), monthly: [rent, power], jobs: [{ ...job([stub("2026-12-11")]), depositTo: "1" }], recur: [].concat(a), ...o }, "2026-12-12");
const isos = (a, code) => a.get(`(${code}).map(d=>ymd(d))`).join(" ");
check("recurring: dates for every schedule", () => {
  const a = paid([]), f = (o, to) => isos(a, `recurDates(${JSON.stringify(rec(o))},new Date("${to}T00:00"))`);
  assert.equal(f({}, "2026-12-31"), "2026-12-14 2026-12-21 2026-12-28");
  assert.equal(f({ freq: "biweekly" }, "2027-01-15"), "2026-12-14 2026-12-28 2027-01-11");
  assert.equal(f({ freq: "monthly", date: "2026-12-31" }, "2027-03-31"), "2026-12-31 2027-01-31 2027-02-28 2027-03-31");
  assert.equal(f({ freq: "semimonthly", date: "2026-12-15", day2: 1 }, "2027-01-15"), "2026-12-15 2027-01-01 2027-01-15");
  assert.equal(f({ done: "2026-12-21" }, "2026-12-31"), "2026-12-28"); assert.equal(f({ off: true }, "2026-12-31"), ""); assert.equal(f({ from: "cash:99" }, "2026-12-31"), "");
});
check("recurring: comes out of Safe till payday and the extra, once each", () => {
  const b = paid([]), a = paid(rec()); // by the Dec 25 check: the 14th and 21st. By Jan 8: 28th and 4th too
  near(b.get("calc().afterBills") - a.get("calc().afterBills"), 50);
  near(b.get("extraCash(calc()).now") - a.get("extraCash(calc()).now"), 50); near(b.get("extraCash(calc()).month") - a.get("extraCash(calc()).month"), 100);
  near(a.get("calc().netWorth"), b.get("calc().netWorth"), "net worth"); near(a.get("calc().recurMonth"), 108.33);
  a.run("safeInfo()"); assert(a.html("sheetHost").includes("Recurring deposits by then"));
  near(b.get("rbPlan().gap") - a.get("rbPlan().gap"), 108.33);
});
check("recurring: only counts when it leaves your spendable cash", () => {
  const cash = [...month().cash, { id: 3, name: "Second Checking", amt: 50 }, { id: 4, name: "Gas Card", amt: 40 }], misc = [{ id: 8, name: "Gas", sync: true, syncFrom: ["cash:4"], budget: 0, spent: 0 }];
  const out = o => paid(rec(o), { cash, misc }).get("calc().recurDueTotal");
  near(out({ to: "cash:3" }), 0, "between everyday accounts"); near(out({ to: "cash:2" }), 50, "to savings"); near(out({ to: "cash:4" }), 50, "to a set-aside account"); near(out({ to: "" }), 50, "not in Ledger");
  near(out({ from: "cash:2" }), 0, "from savings"); near(out({ from: "cash:4" }), 0, "from a set-aside account");
});
check("recurring: warns when they'd run the account too low", () => {
  assert.equal(paid(rec()).get("recurWarnings().length"), 0);
  const a = paid([rec({ amt: 900 }), rec({ id: 71, amt: 200, date: "2026-12-16", to: "" })]);
  // 2000 -900 (14th) -200 (16th) = 900, -80 power on the 20th, -900 on the 21st = -80
  const w = a.get("recurWarnings()")[0]; near(w.hit.bal, 900 - 900); assert.equal(a.get("ymd(recurWarnings()[0].hit.when)"), "2026-12-21");
  a.run("setTab('invest')"); assert(a.html("app").includes("Checking would be at $0.00 on Dec 21, under the $100.00 you keep there"));
  assert(a.get("collectAlerts()").some(x => x.title === "Recurring deposits may be too much"));
});
check("recurring: paychecks and bills on that account count in the warning", () => {
  const bill = { ...power, amt: 1500, acct: "Checking" }, t = rec({ amt: 450, date: "2026-12-28" });
  // 2000 - 1500 (20th) + 1280 (25th) - 450 (28th) ... stays above 100
  const a = paid(t, { monthly: [bill] }), w = a.get("accountAhead(S.cash[0])"); near(w.events.reduce((s, e) => s + e.amt, 0), -1500 + 1280 * 2 - 450 * 3); assert.equal(w.hit, null);
  // the paycheck's account isn't known: only look as far as the day before it
  assert.equal(paid(t, { monthly: [bill], jobs: [job([stub("2026-12-11")])] }).get("ymd(accountAhead(S.cash[0]).end)"), "2026-12-24");
});
check("recurring: asks when the day comes, and yes moves the money once", () => {
  const d = { ...month(), monthly: [rent, { ...power, due: 28 }], recur: [rec()] }, a = open(d, "2026-12-21");
  assert(a.get("openRecurAsk()")); near(a.get("calc().recurDueTotal"), 50, "still to come until answered");
  a.run("recurAnswer(70,'2026-12-14','move')"); near(a.get("S.cash[0].amt"), 1975); near(a.get("S.invest[0].amt"), 35); assert.equal(a.get("recurPending().length"), 1); assert(a.html("sheetHost").includes("Dec 21"));
  a.run("recurAnswer(70,'2026-12-21','yes')"); near(a.get("S.cash[0].amt"), 1975); assert.equal(a.get("recurPending().length"), 0); assert.equal(a.html("sheetHost"), "");
  assert.equal(a.get("ymd(recurNext(S.recur[0]))"), "2026-12-28"); a.run("doUndo();doUndo()"); near(a.get("S.cash[0].amt"), 2000);
  const b = open(d, "2026-12-14"); b.run("recurAnswer(70,'2026-12-14','later')"); assert.equal(b.get("recurPending().length"), 0); near(b.get("calc().recurDueTotal"), 25);
});
check("recurring: add, change the date, skip, pause, delete", () => {
  const a = paid([]); a.run("openRecur(null);recurSet('amt','40');recurSet('to','invest:6');recurSet('date','2026-12-12');saveRecur()");
  assert.equal(a.get("S.recur.length"), 1); assert.equal(a.get("recurPending().length"), 1, "today counts"); assert.deepEqual(a.saved().recur[0].from, "cash:1");
  a.run("closeSheet();openRecur(S.recur[0].id)"); assert(/\$173\.33 a month/.test(a.html("sheetHost"))); a.run("recurSet('date','2026-12-17');saveRecur()"); assert.equal(isos(a, 'recurDates(S.recur[0],new Date("2026-12-31T00:00"))'), "2026-12-17 2026-12-24 2026-12-31");
  a.run("openRecur(S.recur[0].id);recurSkip()"); assert.equal(a.get("ymd(recurNext(S.recur[0]))"), "2026-12-24");
  a.run("openRecur(S.recur[0].id);recurSet('amt','60');saveRecur()"); assert.equal(a.get("ymd(recurNext(S.recur[0]))"), "2026-12-24", "a new amount keeps the skip"); near(a.get("S.recur[0].amt"), 60);
  a.run("openRecur(S.recur[0].id);F.off=!F.off;saveRecur()"); near(a.get("calc().recurDueTotal"), 0); a.run("setTab('invest')"); assert(a.html("app").includes("Paused"));
  a.run("openRecur(S.recur[0].id);delRecur()"); assert.equal(a.get("S.recur.length"), 0);
});
check("recurring: follows an account moved to Investments, and survives a deleted one", () => {
  const cash = [...month().cash, { id: 3, name: "Trading", amt: 50 }], a = paid(rec({ to: "cash:3" }), { cash, monthly: [rent, power], jobs: [job([])] });
  a.confirms?.push?.(true); a.run("openEdit('cash',3);cashToInvest()"); assert.equal(a.get("S.recur[0].to"), "invest:3"); assert.equal(a.get("recurToName(S.recur[0])"), "Trading");
  a.run("S.cash=S.cash.filter(x=>x.id!==1)"); near(a.get("calc().recurDueTotal"), 0); a.run("setTab('accounts')"); assert(a.html("app").includes("is gone. Tap to pick another"));
  for (const s of ["openRecur(70)", "openRecur(null)", "openAddMenu()"]) { a.run("closeSheet();" + s); assert(!/NaN|undefined|Invalid Date/.test(a.html("sheetHost")), s); }
  assert(open({}, "2026-12-12").get("Array.isArray(S.recur)"));
});

// ---------- paychecks marked as in ----------
const co = (o = {}) => ({ ...job([stub("2026-12-11")]), ...o });
const early = (o = {}, day = "2026-12-23") => open({ cash: [{ id: 1, name: "Checking", amt: 1400 }, { id: 2, name: "Pay App", amt: 200 }, { id: 3, name: "Rainy Day", amt: 50, savings: true }], invest: [{ id: 6, name: "App Stocks", amt: 10 }],
  monthly: [{ id: 3, name: "Vet", amt: 90, due: 26 }, { id: 4, name: "Rent", amt: 700, due: 1, paid: true }], jobs: [co()], ...o }, day);
const cashes = a => a.get("[...S.cash,...S.invest].map(x=>x.amt)");
const sum = "(()=>{const c=calc(),x=extraCash(c);return {due:c.dueBeforeTotal,safe:c.afterBills,pay:ymd(c.payday),until:ymd(c.until),month:c.monthNetMin,gross:c.monthGrossMin,year:c.yearNetMin,checks:x.checks.length,income:x.income,cash:c.cashTotal}})()";
check("payday: a check that's in early stops counting, and the next one keeps its date", () => {
  const a = early(), was = a.get(sum);
  assert.equal(was.pay, "2026-12-25"); assert.equal(was.checks, 1); near(was.income, 1280); near(was.month, 2560);
  a.run("setTab('budget')"); assert(a.html("app").includes("My Dec 25 paycheck is in"));
  a.run("openPayIn(1,'2026-12-25');savePayIn(true)"); const now = a.get(sum);
  assert.equal(now.pay, "2027-01-08"); assert.equal(now.until, "2027-01-08"); assert.equal(now.checks, 0); near(now.income, 0);
  near(now.cash, was.cash, "balances untouched"); near(now.due, 790, "bills up to Jan 8"); near(now.month, 2560, "still this month's pay"); near(now.gross, was.gross); near(now.year, was.year);
  assert(a.html("app").includes("Dec 25 paycheck came early") && !a.html("app").includes("My Dec 25 paycheck is in") && a.html("app").includes("Jan 8"));
  assert(!a.get("activeAlerts").some(x => /undefined|NaN/.test(x.body)));
  a.run("doUndo()"); assert.deepEqual(a.get(sum), was);
  a.run("doRedo();undoPayIn(1,'2026-12-25')"); assert.deepEqual(a.get(sum), was);
});
check("payday: the mark survives a restart, payday itself and the days after", () => {
  const a = early(); a.run("openPayIn();savePayIn(true)");
  for (const [day, pay] of [["2026-12-24", "2027-01-08"], ["2026-12-25", "2027-01-08"], ["2026-12-28", "2027-01-08"], ["2027-01-08", "2027-01-08"], ["2027-01-09", "2027-01-22"]]) {
    const b = openLedger({ today: day, saved: a.saved() }); assert.equal(b.get(sum).pay, pay, day); if (day < "2027") near(b.get(sum).month, 2560, day);
  }
});
check("payday: the stub that comes later isn't added to the balances again", () => {
  const a = early({ jobs: [co({ depositTo: "1" })] }); a.run("openPayIn();savePayIn(true)"); const was = cashes(a), s = a.get(sum);
  a.run("openStub(1);stField('payDate','2026-12-25');stDepositHTML()"); assert.equal(a.get("F.depositTo"), "");
  a.run("F.earnings=[{name:'Regular',hours:80,rate:20,cur:1600,ytd:1600}];F.deductions=[];F.taxes=[{name:'Tax',cur:320,ytd:320}];saveStub()");
  assert.equal(a.get("S.jobs[0].stubs.length"), 2); assert.deepEqual(cashes(a), was); assert.equal(a.get("S.jobs[0].depositTo"), "1", "still remembers the usual account");
  near(a.get(sum).month, s.month, "the check counts once"); assert.equal(a.get(sum).pay, "2027-01-08");
  // a stub for the check after it goes back to the usual account
  a.run("openStub(1);stField('payDate','2026-12-25')"); a.run("stField('payDate','2027-01-08')"); assert.equal(a.get("F.depositTo"), "1");
});
check("payday: only this job's check, and nothing to mark when it's far off", () => {
  const a = early({ jobs: [co(), { ...co(), id: 2, name: "Side Co", payAnchor: "2026-12-29" }] }); a.run("openPayIn(1,'2026-12-25');savePayIn(true)");
  assert.equal(a.get(sum).pay, "2026-12-29"); assert.equal(a.get(sum).checks, 1); a.run("setTab('budget')"); assert(a.html("app").includes("My Dec 29 paycheck is in · Side Co"));
  const b = early({}, "2026-12-14"); b.run("setTab('budget')"); assert(!b.html("app").includes("paycheck is in")); b.run("openPayIn()"); assert(b.alerts[0].includes("Dec 25")); assert.equal(b.get("(S.jobs[0].got||[]).length"), 0);
});
check("payday: adding it to one account, and undoing it", () => {
  const a = early(); a.run("openPayIn();F.one='1';payAmt2('1250.55');savePayIn(false)"); near(a.get("S.cash[0].amt"), 2650.55); near(a.get(sum).month, 1280 + 1250.55, "the real amount"); assert.equal(a.get("S.jobs[0].depositTo"), "1");
  a.run("undoPayIn(1,'2026-12-25')"); near(a.get("S.cash[0].amt"), 1400); assert.equal(a.get(sum).pay, "2026-12-25");
  a.run("openPayIn();payAmt2('1250.55');savePayIn(false);S.cash[0].amt=2700;addLog({name:'Checking',action:'auto updated',delta:49.45,cat:'cash',ts:Date.now()+1000});persist()");
  a.run("undoPayIn(1,'2026-12-25')"); near(a.get("S.cash[0].amt"), 2700, "a balance read since then is left alone");
  const b = early(); b.run("openPayIn();F.one='1';savePayIn(false)"); assert(b.alerts[0].includes("take-home amount")); near(b.get("S.cash[0].amt"), 1400);
});

// ---------- splits ----------
const work = { id: 90, from: "job:1", rows: [{ to: "cash:1", pct: 60 }], rest: "cash:2", since: "2026-12-01" }, app = { id: 91, from: "cash:2", rows: [{ to: "cash:3", pct: 12.5 }, { to: "invest:6", pct: 33.33 }], rest: "cash:2", since: "2026-12-01" };
check("split: the parts always add up to the deposit", () => {
  const a = early(); a.run(`S.splits=${JSON.stringify([work, app])}`);
  let seed = 7; const rnd = n => (seed = seed * 16807 % 2147483647) % n;
  for (let i = 0; i < 400; i++) {
    const amt = rnd(500000) / 100, n = 2 + rnd(5), hs = []; let left = 10000; for (let k = 1; k < n; k++) { const h = rnd(left + 1); hs.push(h); left -= h; } hs.push(left);
    const p = a.get(`splitCents(${amt},${JSON.stringify(hs.map((h, k) => ({ to: "x" + k, h })))})`);
    assert.equal(p.reduce((s, x) => s + Math.round(x.amt * 100), 0), Math.round(amt * 100), amt + " " + hs);
    p.forEach((x, k) => assert(Math.abs(x.amt * 100 - amt * hs[k] / 100) < 1.0001, "within a cent of its share"));
  }
  assert.deepEqual(a.get("splitCents(100,[{to:'a',h:3333},{to:'b',h:3333},{to:'c',h:3334}]).map(x=>x.amt)"), [33.33, 33.33, 33.34]);
  assert.deepEqual(a.get("splitCents(0.01,[{to:'a',h:5000},{to:'b',h:5000}]).map(x=>x.amt)"), [0.01, 0]);
});
check("split: a paycheck goes to every account, both levels, once", () => {
  const a = early({ splits: [work, app] }); a.run("openPayIn()"); assert(a.html("payRows") || a.html("sheetHost").includes("App Stocks"));
  a.run("payAmt2('1000');savePayIn(false)");
  // 600 to Checking; 400 to Pay App, of which 50 goes to Rainy Day and 133.32 to App Stocks
  assert.deepEqual(cashes(a), [2000, 416.68, 100, 143.32]); assert.equal(a.get(sum).pay, "2027-01-08"); assert.equal(a.get("payAsks().length"), 0);
  a.run("undoPayIn(1,'2026-12-25')"); assert.deepEqual(cashes(a), [1400, 200, 50, 10]);
});
check("split: parts can land on different days", () => {
  const a = early({ splits: [work, app] }), was = a.get(sum); a.run("openPayIn();payAmt2('1000');F.st['cash:1']='wait';savePayIn(false)");
  assert.deepEqual(cashes(a), [1400, 416.68, 100, 143.32]); const mid = a.get(sum); assert.equal(mid.pay, "2026-12-25", "still waiting for the rest"); assert.equal(mid.checks, 1); near(mid.income, 600); near(mid.month, 1280 + 1000);
  a.run("setTab('budget')"); assert(a.html("app").includes("$600.00 of my Dec 25 check just came in") && a.html("app").includes("partly in"));
  const b = openLedger({ today: "2026-12-25", saved: a.saved() }); assert(b.html("sheetHost").includes("Is the rest of this paycheck in?")); b.run("savePayIn(false)");
  assert.deepEqual(cashes(b), [2000, 416.68, 100, 143.32]); assert.equal(b.get(sum).pay, "2027-01-08"); near(b.get(sum).month, 1280 + 1000); assert(was.checks === 1);
  // first part marked without an amount: the total is asked for later, and the first part isn't added
  const c = early({ splits: [work] }); c.run("openPayIn();F.st['cash:2']='in';F.st['cash:1']='wait';savePayIn(false)"); assert.deepEqual(cashes(c), [1400, 200, 50, 10]); near(c.get(sum).income, 768);
  c.run("openPayIn();savePayIn(false)"); assert(c.alerts.some(x => x.includes("take-home"))); c.run("payAmt2('1000');savePayIn(false)"); assert.deepEqual(cashes(c), [2000, 200, 50, 10]);
});
check("split: a balance that already went up isn't added to again", () => {
  const a = early({ splits: [work] }); a.run("window.ledgerBankResult({mode:'app',results:[{key:'cash:2',ok:true,amount:580}]})"); near(a.get("S.cash[1].amt"), 580);
  a.run("openPayIn();payAmt2('1000')"); assert(a.html("payRows").includes("looks like it's already there")); a.run("savePayIn(false)"); assert.deepEqual(cashes(a).slice(0, 2), [2000, 580]);
  // and a reading after Ledger added it sets the real number instead of adding
  a.run("window.ledgerBankResult({mode:'site',results:[{key:'cash:1',ok:true,amount:1995}]})"); near(a.get("S.cash[0].amt"), 1995);
});
check("split: asks on payday, not before, and 'not yet' waits a day", () => {
  const d = { splits: [work] }; assert(!early(d, "2026-12-24").html("sheetHost").includes("Is this paycheck in?"));
  const a = early(d, "2026-12-25"); assert(a.html("sheetHost").includes("Is this paycheck in?")); a.run("payLater()"); assert.equal(a.html("sheetHost"), ""); assert.equal(a.get("payAsks().length"), 0);
  const b = openLedger({ today: "2026-12-26", saved: a.saved() }); assert(b.html("sheetHost").includes("Is this paycheck in?")); b.run("savePayIn(true)"); assert.deepEqual(cashes(b), [1400, 200, 50, 10]); assert.equal(b.html("sheetHost"), "");
  assert.equal(early({}, "2026-12-25").html("sheetHost"), "", "no split, no question");
  assert.equal(early({ splits: [{ ...work, since: "2026-12-26" }] }, "2026-12-26").html("sheetHost"), "", "not for a check from before the split");
  assert.equal(early({ splits: [work], jobs: [co({ stubs: [stub("2026-12-25"), stub("2026-12-11")] })] }, "2026-12-25").html("sheetHost"), "", "its stub is in");
});
check("split: percentages that don't work are refused, and leftovers go where you say", () => {
  const a = early(), save = (rows, rest) => { a.alerts.length = 0; a.run(`openSplit('job:1');F.rows=${JSON.stringify(rows)};F.rest='${rest || ""}';renderSplit();saveSplit()`); return a.alerts[0] || ""; };
  assert(save([{ to: "cash:1", pct: 60 }, { to: "cash:2", pct: 45 }]).includes("5% too much")); assert(save([{ to: "cash:1", pct: 60 }]).includes("other 40%")); assert(save([{ to: "cash:1", pct: 50 }, { to: "cash:1", pct: 50 }]).includes("twice"));
  assert(save([{ to: "", pct: 50 }, { to: "cash:1", pct: 50 }]).includes("Pick an account")); assert(save([]).includes("Add an account")); assert.equal(a.get("S.splits.length"), 0);
  assert.equal(save([{ to: "cash:1", pct: 33.33 }, { to: "cash:2", pct: 66.67 }]), ""); assert.deepEqual(a.get("splitRows('job:1').map(r=>r.h)"), [3333, 6667]);
  a.run("openPayIn();openSplit('job:1');saveSplit()"); assert(a.html("sheetHost").includes("Have Ledger add it") || a.html("sheetHost").includes("have Ledger add it"), "back to the paycheck"); a.run("closeSheet()");
  assert.equal(save([{ to: "cash:1", pct: 90 }], "cash:1"), ""); assert.deepEqual(a.get("splitRows('job:1')"), [{ to: "cash:1", h: 10000 }]); assert.equal(a.get("S.splits.length"), 1);
  a.run("openSplit('cash:2');F.rows=[{to:'cash:2',pct:100}];saveSplit()"); assert(a.alerts.some(x => x.includes("nothing to split"))); a.run("openSplit('job:1');delSplit()"); assert.equal(a.get("S.splits.length"), 0);
});
check("split: a stub's net pay goes by percent, and editing or deleting it follows", () => {
  const a = early({ splits: [work, app] }), fill = (tax, day) => `F.earnings=[{name:'Regular',hours:80,rate:20,cur:1600,ytd:1600}];F.deductions=[];F.taxes=[{name:'Tax',cur:${tax},ytd:${tax}}];saveStub()`;
  a.run("openStub(1);stField('payDate','2026-12-23')"); assert.equal(a.get("F.depositTo"), "split"); a.run(fill(600)); assert.deepEqual(cashes(a), [2000, 416.68, 100, 143.32]); assert.equal(a.get(sum).pay, "2027-01-08");
  const id = a.get("S.jobs[0].stubs[0].id"); a.run("S.splits[0].rows[0].pct=10;persist()"); a.run(`editStub(1,${id});${fill(600)}`); assert.deepEqual(cashes(a), [2000, 416.68, 100, 143.32], "same net, nothing moves");
  a.run("S.splits[0].rows[0].pct=60;persist()"); a.run(`editStub(1,${id});${fill(500)}`); near(cashes(a).reduce((x, y) => x + y), 1660 + 1100); near(cashes(a)[0], 2060);
  a.run(`delStub(1,${id})`); assert.deepEqual(cashes(a), [1400, 200, 50, 10]);
});
check("split: old stubs with one account still edit and delete", () => {
  const old = { ...stub("2026-12-11"), id: 55, earnings: [{ name: "Regular", hours: 80, rate: 20, cur: 1600, ytd: 1600 }], deductions: [], taxes: [{ name: "Tax", cur: 320, ytd: 320 }], pto: [], summary: { cur: { net: 1280 }, ytd: {} }, deposited: { to: 1, amt: 1280 } };
  const a = early({ jobs: [co({ stubs: [old], depositTo: "1" })] }); a.run("editStub(1,55);F.taxes[0].cur=420;saveStub()"); near(a.get("S.cash[0].amt"), 1300); assert.deepEqual(a.get("S.jobs[0].stubs[0].deposited"), { to: 1, amt: 1180 });
  a.run("delStub(1,55)"); near(a.get("S.cash[0].amt"), 120);
});
check("split: forecasts put each part of a coming check in its own account", () => {
  const a = early({ splits: [work, { ...app, rows: [{ to: "cash:3", pct: 50 }] }] }), x = a.get(sum); near(x.income, 1280 * 0.6 + 1280 * 0.4 / 2, "the savings share isn't spendable"); near(x.month, 2560, "but it's still income");
  assert.deepEqual(a.get("accountAhead(S.cash[0]).events.filter(e=>e.name==='Example Co').map(e=>e.amt)"), [768, 768, 768]); assert.deepEqual(a.get("accountAhead(S.cash[1]).events.filter(e=>e.name==='Example Co').map(e=>e.amt)"), [256, 256, 256]);
  a.run("extraInfo()"); assert(a.html("sheetHost").includes("Leaves out $256.00"));
});
check("split: add money can split, move money doesn't", () => {
  const a = early({ splits: [app] }); a.run("addMoneyTo(2);F.amt=100;amSplit()"); assert(a.html("amSplit").includes("App Stocks")); a.run("saveAddMoney()"); assert.deepEqual(cashes(a), [1400, 254.17, 62.5, 43.33]);
  a.run("addMoneyTo(2);F.amt=100;F.split=false;saveAddMoney()"); near(a.get("S.cash[1].amt"), 354.17); a.run("moveMoneyTo(1);F.to='cash:2';F.amt=10;saveMoveMoney()"); near(a.get("S.cash[1].amt"), 364.17); near(a.get("S.cash[2].amt"), 62.5);
});
check("split: a deleted or moved account is handled, never paid into", () => {
  const a = early({ splits: [work, app] }); a.run("S.cash=S.cash.filter(x=>x.id!==1);persist()"); assert.equal(a.get("splitRows('job:1')"), null); a.run("setTab('accounts')"); assert(a.html("app").includes("is gone. Tap to fix"));
  a.run("openPayIn();payAmt2('1000');savePayIn(false)"); assert(a.alerts.some(x => x.includes("Fix the split"))); a.run("savePayIn(true)"); assert.equal(a.get(sum).pay, "2027-01-08"); assert.deepEqual(cashes(a), [200, 50, 10]);
  const b = early({ splits: [work, app] }); b.run("openEdit('cash',3);cashToInvest()"); assert.equal(b.get("S.splits[1].rows[0].to"), "invest:3"); b.run("openEdit('cash',2);cashToInvest()"); assert(b.alerts.some(x => x.includes("deposit split")));
});
check("split: every new sheet draws clean, and old data and backups load", () => {
  const a = early({ splits: [work, app] }, "2026-12-24"), bad = /NaN|undefined|Invalid Date|\[object/;
  for (const s of ["openPayIn()", "openSplit('job:1')", "openSplit('cash:2')", "openSplit('cash:1')", "pickSplit('cash')", "openJobEdit(1)", "openStub(1)", "openAddMenu()", "addMoneyTo(2)", "openPayIn();F.amt=1280;renderPayIn()", "setTab('accounts');closeSheet()", "setTab('budget')"]) { a.run("closeSheet();" + s); for (const id of ["sheetHost", "app"]) assert(!bad.test(a.html(id)), s); }
  const b = early({ splits: [{ from: 5 }, "x", { id: 1, from: "job:1" }], jobs: [co({ got: "x" })] }); b.run("setTab('accounts');setTab('budget');openPayIn()"); assert.equal(b.get("S.splits.length"), 1); assert.deepEqual(b.get("S.jobs[0].got"), []);
});

console.log(failed ? `\n${failed} of ${ran} money checks FAILED` : `\n${ran} money checks passed`);
process.exit(failed || !ran ? 1 : 0);
