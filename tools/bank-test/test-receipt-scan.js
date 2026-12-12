// Tests Scan receipt from Log expense: total, tax, paying account and category (made-up data only).
// Run: node tools/bank-test/test-receipt-scan.js  (needs jsdom on NODE_PATH)
const fs = require("fs"), path = require("path"), assert = require("assert");
const { JSDOM } = require("jsdom");
const html = fs.readFileSync(path.join(__dirname, "../../app/src/main/assets/ledger.html"), "utf8");
let scans = [];
function open(saved) {
  return new JSDOM(html, {
    url: "https://ledger.test/", runScripts: "dangerously", pretendToBeVisual: true,
    beforeParse(w) {
      const Real = w.Date, NOW = new Real(2026, 11, 11, 10).getTime();
      class FakeDate extends Real { constructor(...a) { a.length ? super(...a) : super(NOW); } static now() { return NOW; } }
      w.Date = FakeDate;
      w.localStorage.setItem("ledger-v1", JSON.stringify(saved));
      w.confirm = () => true; w.alert = () => {}; w.scrollTo = () => {};
      w.Android = { notify() {}, setSchedule() {}, listBackups: () => "[]", autoBackup() {}, bankStatus: () => "{}",
        scanDocument(s) { scans.push(s); }, scanDocumentFor(s, k) { scans.push(s + ":" + k); }, receiptDelete() {}, receiptPhoto: () => "" };
    }
  }).window;
}
function openFlat(saved) { const w = open(saved); w.eval("scanGrid = L => L.map(l => ({ text: l.t }))"); return w; }
const base = () => ({
  monthKey: "2026-12", settings: { notif: false, dueDays: 3 },
  cash: [{ id: 1, name: "Example Checking", amt: 500, last4: "1234", l4type: "card" }, { id: 2, name: "Venmo", amt: 200 }, { id: 3, name: "Cash App", amt: 80 }],
  credit: [{ id: 30, name: "Example Card", debt: 100, limit: 2000, apr: 24, last4: "9876" }],
  monthly: [], annual: [],
  misc: [{ id: 50, name: "Food", budget: 400, spent: 0, acct: "cash:1" }, { id: 51, name: "Fun", budget: 100, spent: 0 }, { id: 52, name: "Household", budget: 100, spent: 0 }],
  health: [{ id: 60, name: "Pharmacy", budget: 50, spent: 0, hcat: "medical" }],
  transport: [{ id: 70, name: "Gas", budget: 150, spent: 0 }]
});
let n = 0; const ok = m => { n++; console.log("ok -", m); };
// rows go in already lined up (the photo straightening has its own checks); this tests what happens after
const lines = rows => rows.map((t, i) => ({ t, x0: 10, y0: 10 + i * 30, x1: 400, y1: 34 + i * 30 }));
const host = w => w.document.getElementById("sheetHost").innerHTML;
const val = (w, id) => w.document.getElementById(id).value;

// 1) Venmo receipt, opened from Misc > Food
let w = openFlat(base());
w.eval("expenseEntry('misc',50)");
assert(host(w).includes("Scan receipt"), "Log expense has a Scan receipt button");
w.eval("expScan()");
assert(host(w).includes("Take a photo"), "opens the photo / file chooser");
w.eval("scanGo('camera')");
assert.deepStrictEqual(scans, ["camera:receipt"]);
w.ledgerScanResult({ lines: lines(["GREEN LEAF CAFE", "12 Example St", "12/10/2026 6:42 PM", "Sandwich 9.50", "Soup 4.25",
  "Subtotal 13.75", "Tax 1.03", "Tip 2.00", "Total 16.78", "Paid with Venmo", "Thank you"]) });
assert.strictEqual(val(w, "rcAmt"), "16.78"); assert.strictEqual(val(w, "rcTax"), "1.03");
assert.strictEqual(val(w, "rcCat"), "misc:50", "keeps the category you came from");
assert.strictEqual(val(w, "rcPay"), "cash:2", "Venmo on the receipt picks the Venmo account");
assert(host(w).includes("receipt shows Venmo"));
ok("Venmo receipt from Food: total, tax, Food kept, paid from Venmo");
w.eval("scanReceiptSave()");
const S = () => w.eval("S");
assert.strictEqual(S().misc.find(x => x.id === 50).spent, 16.78);
assert.strictEqual(S().cash.find(x => x.id === 2).amt, 183.22, "deducted from Venmo");
assert.strictEqual(S().cash.find(x => x.id === 1).amt, 500, "Food's own account untouched");
assert.strictEqual(S().receipts[0].tax, 1.03);
ok("Log takes it off Food and Venmo, keeps the receipt with its tax");

// 2) card last 4 matches a credit card; gas station from Food suggests Gas
w = openFlat(base());
w.eval("expenseEntry('misc',50)"); w.eval("expScan()"); w.eval("scanGo('file')");
w.ledgerScanResult({ lines: lines(["SHELL", "Pump # 4", "12/09/2026 08:10", "Unleaded 10.512 GAL", "Fuel Total 34.20", "VISA ************9876", "TOTAL 34.20"]) });
assert.strictEqual(val(w, "rcPay"), "credit:30", "last 4 9876 = Example Card");
assert(host(w).includes("Use it") && host(w).includes("Gas"), "offers the Gas category");
w.eval("rcUseAlt('transport:70')");
assert.strictEqual(val(w, "rcCat"), "transport:70");
assert.strictEqual(val(w, "rcPay"), "credit:30", "switching category keeps the card from the receipt");
w.eval("scanReceiptSave()");
assert.strictEqual(S().transport.find(x => x.id === 70).spent, 34.2);
assert.strictEqual(S().credit.find(x => x.id === 30).debt, 134.2);
ok("card ending 9876 charges Example Card; Gas offered and used");

// 3) from the main Scan menu: store picks the category; no payment shown = category's account
w = openFlat(base());
w.eval("scanChooser('receipt',null,false)"); w.eval("scanGo('camera')");
w.ledgerScanResult({ lines: lines(["FOOD LION", "Bananas 1.29", "Bread 2.99", "Tax 0.09", "TOTAL 4.37", "CASH 5.00", "CHANGE 0.63"]) });
assert.strictEqual(val(w, "rcCat"), "misc:50", "grocery store goes to Food");
assert.strictEqual(val(w, "rcPay"), "cash:1", "falls back to Food's assigned account");
ok("grocery store suggests Food; no card on receipt uses Food's account");

// 4) unknown card last 4 is mentioned; cancel goes back to Log expense
w = openFlat(base());
w.eval("expenseEntry('misc',51)"); w.eval("expScan()"); w.eval("scanGo('camera')");
w.ledgerScanResult({ lines: lines(["GAMESTOP", "Game 59.99", "Tax 4.20", "Total 64.19", "MASTERCARD XXXX5555"]) });
assert(host(w).includes("ending 5555, no account has that Last 4"));
assert.strictEqual(val(w, "rcCat"), "misc:51");
w.eval("scanBack()");
assert(host(w).includes("Log expense") && w.eval("editing.id") === 51, "Cancel returns to Log expense for Fun");
ok("unknown card is named; Cancel goes back to Log expense");

// 5) memory beats the store guess next time
w = openFlat(Object.assign(base(), { scanMap: { "food lion": { tgt: "misc:52", pay: "cash:3" } } }));
w.eval("scanChooser('receipt',null,false)"); w.eval("scanGo('camera')");
w.ledgerScanResult({ lines: lines(["FOOD LION #123", "Milk 3.49", "TOTAL 3.49"]) });
assert.strictEqual(val(w, "rcCat"), "misc:52"); assert.strictEqual(val(w, "rcPay"), "cash:3");
ok("saved choice for a store (even with a store number) wins");
console.log(n + " passed");
process.exit(0);
