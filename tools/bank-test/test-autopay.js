// Tests the autopay switch and the "Did autopay go through?" check (made-up data only).
// Run: node tools/bank-test/test-autopay.js  (needs jsdom on NODE_PATH)
const fs = require("fs"), path = require("path"), assert = require("assert");
const { JSDOM } = require("jsdom");
const html = fs.readFileSync(path.join(__dirname, "../../app/src/main/assets/ledger.html"), "utf8");
let schedule = [], notes = [];
function open(saved) {
  return new JSDOM(html, {
    url: "https://ledger.test/", runScripts: "dangerously", pretendToBeVisual: true,
    beforeParse(w) {
      // pretend it's Dec 6, 2026
      const Real = w.Date, NOW = new Real(2026, 11, 6, 10).getTime();
      class FakeDate extends Real { constructor(...a) { a.length ? super(...a) : super(NOW); } static now() { return NOW; } }
      w.Date = FakeDate;
      w.localStorage.setItem("ledger-v1", JSON.stringify(saved));
      w.confirm = () => true; w.alert = () => {}; w.scrollTo = () => {};
      w.Android = { notify(t, b) { notes.push(t + ": " + b); }, setSchedule(j) { schedule = JSON.parse(j); }, listBackups: () => "[]", autoBackup() {}, bankStatus: () => "{}" };
    }
  }).window;
}
const data = {
  monthKey: "2026-12",
  settings: { notif: true, dueDays: 3 },
  cash: [{ id: 1, name: "Everyday", amt: 900 }],
  monthly: [
    { id: 10, name: "Phone Plan", due: 3, amt: 50, debt: 300, apr: 0, note: "Autopay", paid: false },
    { id: 11, name: "Pet Plan", due: 2, amt: 25, note: "auto-pay on the 2nd", paid: false, acct: "Everyday" },
    { id: 12, name: "Rent", due: 1, amt: 800, note: "", paid: false },
    { id: 13, name: "Gym", due: 28, amt: 30, note: "", paid: false },
    { id: 14, name: "Streaming", due: 4, amt: 12, note: "autopay", autopay: false, paid: false }
  ],
  annual: [{ id: 20, name: "Car Insurance", date: "2026-12-01", amt: 120, paid: false, recur: true, autopay: true }],
  credit: [], misc: [], health: [], transport: []
};
let n = 0; const ok = m => { n++; console.log("ok -", m); };
let w = open(data);
const S = () => w.eval("S");
const bill = id => S().monthly.find(x => x.id === id);
const host = () => w.document.getElementById("sheetHost").innerHTML;

// notes that say autopay turn the switch on once; a switch already set stays as set
assert.strictEqual(bill(10).autopay, true);
assert.strictEqual(bill(11).autopay, true);
assert.strictEqual(bill(12).autopay, false);
assert.strictEqual(bill(14).autopay, false, "a switch you turned off stays off");
assert.strictEqual(bill(10).note, "Autopay", "the note is kept");
ok("bills with autopay in their note get the switch on, notes kept");

// tag shows in the bills checklist and on Debt payoff
w.eval("setTab('monthly')");
assert.strictEqual((w.document.getElementById("app").innerHTML.match(/chip g">Autopay/g) || []).length, 3, "Phone Plan, Pet Plan, and this month's copy of Car Insurance");
w.eval("setTab('debt')");
assert(w.document.getElementById("app").innerHTML.includes('chip g">Autopay'));
ok("Autopay tag shows on bills and Debt payoff");

// the pop-up asks about the past-due autopay bills only (not Rent, not Gym on the 28th)
assert(host().includes("Did autopay go through?"));
assert(host().includes("Phone Plan") && host().includes("Pet Plan") && host().includes("Car Insurance"));
assert(!host().includes("Rent") && !host().includes("Gym"));
ok("pop-up lists the autopay bills that are due");

// Yes ticks it paid, like the check box
w.apAnswer("monthly", 10, "yes");
assert.strictEqual(bill(10).paid, true);
assert(!host().includes("Phone Plan"));
ok("Yes marks it paid");

// No leaves it unpaid and flags it
w.apAnswer("monthly", 11, "no");
assert.strictEqual(bill(11).paid, false);
assert.strictEqual(bill(11).apNo, "2026-12-02");
assert(!host().includes("Pet Plan"));
w.eval("setTab('monthly')");
assert(w.document.getElementById("app").innerHTML.includes("Autopay didn't go through"));
assert(w.eval("collectAlerts()").some(a => a.title === "Autopay didn't go through"));
ok("No keeps it unpaid, flags it and alerts");

// annual bill: Not sure yet asks again tomorrow; pop-up closes when nothing's left
w.apAnswer("annual", 20, "later");
assert.strictEqual(host().trim(), "");
assert.strictEqual(S().annual[0].apLater, "2026-12-06");
ok("Not sure yet closes the pop-up for today");

// undo brings back the Yes
w.eval("doUndo()");
assert(!bill(11).apNo, "undo takes back the No");
w.eval("doUndo()");
assert.strictEqual(bill(10).paid, false, "undo takes back the Yes");
w.eval("doRedo()"); w.eval("doRedo()");
assert.strictEqual(bill(10).paid, true);
assert.strictEqual(bill(11).apNo, "2026-12-02");
ok("undo and redo work on an answer");

// reopen the app: nothing asked again today
const saved = w.localStorage.getItem("ledger-v1");
w = open(JSON.parse(saved));
assert.strictEqual(host().trim(), "");
ok("reopening the same day doesn't ask again");

// the switch in the edit sheet, and the annual copy in this month's bills follows it
w.openEdit("monthly", 13);
assert(host().includes("Autopay is on"));
w.eval("fSetBool('autopay',true)"); w.saveSheet();
assert.strictEqual(bill(13).autopay, true);
w.openEdit("annual", 20); w.eval("fSetBool('autopay',false)"); w.saveSheet();
assert.strictEqual(S().annual[0].autopay, false);
assert(S().monthly.filter(m => m.fromAnnual === 20).every(m => m.autopay === false));
ok("switch saves from the edit sheet; annual copy follows");

// native reminders: autopay label and a next-day check
const sch = w.eval("buildSchedule()");
assert(sch.some(x => x.t === "Autopay today" && x.b.includes("Gym") && x.d === "2026-12-28"));
assert(sch.some(x => x.t === "Did autopay go through?" && x.d === "2026-12-29"));
ok("reminders say autopay and check the day after");

// back button on the pop-up = ask tomorrow
const d2 = JSON.parse(JSON.stringify(data)); d2.monthly.forEach(b => { if (b.id === 13) { b.due = 5; b.autopay = true; } });
w = open(d2);
assert(host().includes("Gym"));
assert.strictEqual(w.ledgerBack(), true);
assert.strictEqual(host().trim(), "");
assert.strictEqual(bill(13).apLater, "2026-12-06");
ok("Back closes the pop-up until tomorrow");

console.log(n + " passed");
process.exit(0);
