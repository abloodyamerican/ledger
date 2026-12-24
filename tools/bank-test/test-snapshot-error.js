// Tests what the Budget snapshot shows when a save fails, e.g. Google Drive turned off (made-up data only).
// Run: node tools/bank-test/test-snapshot-error.js  (needs jsdom on NODE_PATH)
const fs = require("fs"), path = require("path"), assert = require("assert");
const { JSDOM } = require("jsdom");
const html = fs.readFileSync(path.join(__dirname, "../../app/src/main/assets/ledger.html"), "utf8");
const OFF = "Google Drive is turned off on this phone, so the snapshot couldn't be saved. Turn it back on in Settings > Apps > Drive, then come back to Ledger. Your Drive files stay set up, so nothing needs picking again.";
let writes = 0, failNext = true, picks = 0;
function open(meta) {
  return new JSDOM(html, {
    url: "https://ledger.test/", runScripts: "dangerously", pretendToBeVisual: true,
    beforeParse(w) {
      w.localStorage.setItem("ledger-v1", JSON.stringify({ monthKey: "2026-12", cash: [{ id: 1, name: "Everyday", amt: 500 }], monthly: [], annual: [], credit: [], misc: [{ id: 2, name: "Food", budget: 200, spent: 50 }], health: [], transport: [] }));
      if (meta) w.localStorage.setItem("ledger-v1-snapshot", JSON.stringify(meta));
      w.confirm = () => true; w.alert = () => {}; w.scrollTo = () => {};
      w.Android = {
        notify() {}, setSchedule() {}, listBackups: () => "[]", autoBackup() {}, bankStatus: () => "{}",
        snapshotInfo: () => JSON.stringify({ on: true, md: "ledger-budget.md", json: "ledger-budget.json" }),
        snapshotWrite() { writes++; const f = failNext; setTimeout(() => w.ledgerSnapshotStatus(!f, f ? OFF : ""), 0); },
        snapshotPick() { picks++; }, snapshotOff() {}
      };
    }
  }).window;
}
const tick = () => new Promise(r => setTimeout(r, 20));
let n = 0; const ok = m => { n++; console.log("ok -", m); };

(async () => {
  // an error saved by an older build, with the raw file address in it
  let w = open({ at: Date.now() - 5 * 86400000, key: "x", err: "Couldn't update the snapshot: No content provider: content://com.example.docs.storage/document/abc123" });
  w.eval("openSnapshot()");
  let sheet = w.document.getElementById("sheetHost").innerHTML;
  assert(!sheet.includes("content://"), "no raw file address in the panel");
  assert(sheet.includes("The last save didn't work. Tap Update now to try again."));
  assert(sheet.includes("If Drive isn't in the list, the Drive app is turned off or missing."));
  ok("an old raw error shows as plain words, with the Drive hint");
  w.eval("closeSheet()");

  // an automatic save fails: the banner says what to do, not the address
  w = open(null); writes = 0; failNext = true;
  w.eval("writeSnapshot(true)"); await tick();
  assert.strictEqual(writes, 1);
  const app = () => w.document.getElementById("app").innerHTML;
  assert(app().includes("Budget snapshot: Google Drive is turned off on this phone"), "banner shows the plain message");
  assert(!app().includes("content://"));
  assert.strictEqual(JSON.parse(w.localStorage.getItem("ledger-v1-snapshot")).err, OFF, "message saved for the panel");
  ok("failed automatic save shows the plain Drive message in the banner");

  // the panel shows the same message, and nothing about the saved location changed
  w.eval("openSnapshot()");
  sheet = w.document.getElementById("sheetHost").innerHTML;
  assert(sheet.includes("✗ Google Drive is turned off on this phone"));
  assert(sheet.includes("ledger-budget.md") && sheet.includes("ledger-budget.json"));
  assert.strictEqual(picks, 0, "nothing asks to pick again");
  ok("panel shows the message and keeps the same files");
  w.eval("closeSheet()");

  // Drive turned back on, then back to Ledger: it saves again by itself
  failNext = false;
  Object.defineProperty(w.document, "hidden", { configurable: true, get: () => false });
  w.document.dispatchEvent(new w.Event("visibilitychange")); await tick();
  assert.strictEqual(writes, 2, "retried on return");
  assert.strictEqual(JSON.parse(w.localStorage.getItem("ledger-v1-snapshot")).err, "", "error cleared");
  assert(app().includes("Budget snapshot saved again."));
  ok("coming back to Ledger retries and clears the error");

  // no error: coming back doesn't write again
  w.document.dispatchEvent(new w.Event("visibilitychange")); await tick();
  assert.strictEqual(writes, 2);
  ok("no extra saves when nothing failed");

  console.log(n + " passed");
  process.exit(0);
})().catch(e => { console.error(e); process.exit(1); });
