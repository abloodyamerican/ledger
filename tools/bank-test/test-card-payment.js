// Tests paying a credit card early from Move money (made-up data only).
// Run: node tools/bank-test/test-card-payment.js  (needs jsdom on NODE_PATH)
const fs = require("fs"), path = require("path"), assert = require("assert");
const { JSDOM } = require("jsdom");
const html = fs.readFileSync(path.join(__dirname, "../../app/src/main/assets/ledger.html"), "utf8");
let confirms = [];
function open(saved, now) {
  return new JSDOM(html, {
    url: "https://ledger.test/", runScripts: "dangerously", pretendToBeVisual: true,
    beforeParse(w) {
      const Real = w.Date, NOW = (now || new Real(2026, 11, 11, 10)).getTime();
      class FakeDate extends Real { constructor(...a) { a.length ? super(...a) : super(NOW); } static now() { return NOW; } }
      w.Date = FakeDate;
      w.localStorage.setItem("ledger-v1", JSON.stringify(saved));
      w.confirm = m => { confirms.push(m); return true; }; w.alert = () => {}; w.scrollTo = () => {};
      w.Android = { notify() {}, setSchedule() {}, listBackups: () => "[]", autoBackup() {}, bankStatus: () => "{}" };
    }
  }).window;
}
const base = () => ({
  monthKey: "2026-12",
  settings: { notif: true, dueDays: 3 },
  cash: [{ id: 1, name: "Example Savings", amt: 1000, savings: true }, { id: 2, name: "Example Checking", amt: 500 }],
  credit: [
    { id: 30, name: "Example Card", debt: 800, limit: 2000, apr: 24, link: "L1" },
    { id: 31, name: "Store Card", debt: 50, limit: 500, apr: 0 },
    { id: 32, name: "Spare Card", debt: 0, limit: 300, apr: 0 }
  ],
  monthly: [
    { id: 10, name: "Example Card", due: 20, amt: 100, minAmt: 35, debt: 800, apr: 24, link: "L1", paid: false, autopay: true },
    { id: 11, name: "store card", due: 25, amt: 25, paid: false },
    { id: 12, name: "Rent", due: 1, amt: 700, paid: true }
  ],
  annual: [], misc: [], health: [], transport: []
});
let n = 0; const ok = m => { n++; console.log("ok -", m); };
let w = open(base());
const S = () => w.eval("S");
const bill = id => S().monthly.find(x => x.id === id);
const card = id => S().credit.find(x => x.id === id);
const cash = id => S().cash.find(x => x.id === id);
const host = () => w.document.getElementById("sheetHost").innerHTML;
const move = (fromId, to, amt) => { w.eval(`moveMoneyTo(${fromId})`); w.eval(`F.to=${JSON.stringify(to)};F.amt=${amt};mmCardHint()`); const h = host(); w.eval("saveMoveMoney()"); return h; };

// cards are offered as a destination
w.eval("moveMoneyTo(1)");
assert(host().includes("Pay a credit card") && host().includes('value="credit:30"') && host().includes('value="cash:2"'));
ok("Move money lists credit cards under Pay a credit card");

const mLeft0 = w.eval("calc().mLeft");
// partial: $40 of a $100 bill
let hint = move(1, "credit:30", 40);
assert(hint.includes("partly paid"), "hint warns it'll be partly paid");
assert.strictEqual(cash(1).amt, 960);
assert.strictEqual(card(30).debt, 760);
assert.strictEqual(bill(10).debt, 760, "linked bill balance follows the card");
assert.strictEqual(bill(10).paid, false);
assert.strictEqual(bill(10).paidPart, 40);
assert.strictEqual(w.eval("billLeft(S.monthly.find(b=>b.id===10))"), 60);
assert.strictEqual(Math.round((mLeft0 - w.eval("calc().mLeft")) * 100) / 100, 40, "total due drops by the payment");
assert.strictEqual(cash(2).amt, 500);
ok("partial payment: bank and card go down, bill partly paid, $60 left");

// it's not spending
const spent = ["misc", "health", "transport"].reduce((t, k) => t + S()[k].reduce((s, m) => s + (m.spent || 0), 0), 0);
assert.strictEqual(spent, 0);
assert.strictEqual(S().log[0].action, "card payment");
ok("logged as a card payment, not spending");

// bills tab shows it; Pay a bill offers what's left; autopay ask shows what's left
w.eval("setTab('monthly')");
assert(w.document.getElementById("app").innerHTML.includes("Paid $40.00 early · $60.00 left"));
w.eval("payBillEntry('monthly',10)");
assert(host().includes('value="60"') && host().includes("$40.00 of $100.00 already paid"));
w.eval("closeSheet()");
const later = open(JSON.parse(w.localStorage.getItem("ledger-v1")), new Date(2026, 11, 21, 10));
assert(later.document.getElementById("sheetHost").innerHTML.includes("Did autopay go through?"));
assert(later.document.getElementById("sheetHost").innerHTML.includes("$60.00") && later.document.getElementById("sheetHost").innerHTML.includes("$40.00 paid early"));
ok("bill row, Pay a bill and the autopay check all use what's left");

// the rest pays it off; extra only lowers the balance
hint = move(2, "credit:30", 75);
assert(hint.includes("This pays it") && hint.includes("$15.00"));
assert.strictEqual(bill(10).paid, true);
assert.strictEqual(bill(10).paidPart, 0);
assert.strictEqual(card(30).debt, 685);
assert.strictEqual(bill(10).debt, 685);
assert.strictEqual(cash(2).amt, 425);
assert(w.eval("autopayPending()").every(r => r.id !== 10));
ok("paying more than what's left ticks the bill paid; extra comes off the balance");

// undo puts it all back
w.eval("doUndo()");
assert.strictEqual(card(30).debt, 760); assert.strictEqual(bill(10).paid, false); assert.strictEqual(cash(2).amt, 500); assert.strictEqual(bill(10).paidPart, 40);
w.eval("doRedo()");
assert.strictEqual(bill(10).paid, true);
ok("undo and redo");

// already paid: only the balance changes
hint = move(1, "credit:30", 50);
assert(hint.includes("already paid"));
assert.strictEqual(card(30).debt, 635); assert.strictEqual(bill(10).paid, true);
ok("bill already paid: payment only lowers the balance");

// card with no link: bill found by name
move(1, "credit:31", 25);
assert.strictEqual(card(31).debt, 25); assert.strictEqual(bill(11).paid, true);
ok("unlinked card matches its bill by name");

// paying more than the card owes asks first and leaves a credit
confirms = [];
move(1, "credit:31", 40);
assert(confirms.some(m => m.includes("only owes")));
assert.strictEqual(card(31).debt, -15);
ok("overpaying the card asks first and leaves a credit");

// unticking a bill clears its early part
w.eval("togglePaid('monthly',11)");
assert.strictEqual(bill(11).paid, false); assert(!bill(11).paidPart);
ok("unticking clears the early part");

// new month resets the early part
const d = base(); d.monthKey = "2026-11"; d.monthly[0].paidPart = 30;
const w2 = open(d);
assert.strictEqual(w2.eval("S").monthly[0].paidPart, 0);
assert.strictEqual(w2.eval("S").monthly[0].paid, false);
ok("new month resets the early part");

// one bank account plus a card is enough to move money
const d3 = base(); d3.cash = [d3.cash[1]];
const w3 = open(d3);
w3.eval("openMoveMoney()"); w3.eval("moveMoneyTo(2)");
assert(w3.document.getElementById("sheetHost").innerHTML.includes('value="credit:30"'));
ok("one bank account and a card can use Move money");

// bank to bank still works
const before = cash(2).amt;
w.eval("moveMoneyTo(1)"); w.eval('F.to="cash:2";F.amt=10'); w.eval("saveMoveMoney()");
assert.strictEqual(cash(2).amt, before + 10);
ok("bank to bank still works");
console.log(n + " passed");
process.exit(0);
