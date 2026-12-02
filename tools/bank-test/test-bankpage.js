// Tests the bank page script against the fake bank pages in this folder (no real banks).
// Run: npm install jsdom (once, anywhere on NODE_PATH), then: node tools/bank-test/test-bankpage.js
const fs = require("fs"), path = require("path"), assert = require("assert");
const { JSDOM } = require("jsdom");
const SRC = fs.readFileSync(path.join(__dirname, "../../app/src/main/assets/bank/bankpage.js"), "utf8");
const here = f => fs.readFileSync(path.join(__dirname, f), "utf8");
function page(file, url) {
  const dom = new JSDOM(here(file), { url: url || "https://online.example-cu.test/login", runScripts: "dangerously" });
  const w = dom.window;
  w.eval(SRC);
  w.__ledgerBank._setVisible(el => {
    for (let e = el; e && e.nodeType === 1; e = e.parentElement) if (w.getComputedStyle(e).display === "none") return false;
    return true;
  });
  return w;
}
const J = s => JSON.parse(s);
const sleep = ms => new Promise(r => setTimeout(r, ms));
const HOSTS = ["example-cu.test"];
let n = 0; const ok = m => { n++; console.log("ok -", m); };

(async () => {
  // money parsing
  const w0 = page("accounts.html");
  const m = t => { const r = w0.__ledgerBank._money(t); return r && r.v; };
  assert.strictEqual(m("$1,234.56"), 1234.56); assert.strictEqual(m("-$12.00"), -12);
  assert.strictEqual(m("($12.00)"), -12); assert.strictEqual(m("1,234.56 CR"), 1234.56);
  assert.strictEqual(m("$ 99"), 99); assert.strictEqual(m("4821"), null); assert.strictEqual(m("4.25%"), null);
  assert.strictEqual(m("12/01/2026"), null); assert.strictEqual(m("USD 10.50"), 10.5);
  ok("reads money formats, skips account numbers, rates and dates");

  // two-step login
  let w = page("login-two-step.html");
  let s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(s.user && !s.pw && s.hostOk, "step 1 shows only the user box");
  let f = J(w.__ledgerBank.fill({ hosts: HOSTS, u: "test-user" }));
  assert(f.u && f.submitted); await sleep(450);
  assert.strictEqual(w.__step, "user:test-user");
  assert.strictEqual(w.document.querySelector("input[name=q]").value, "", "search box untouched");
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(s.pw, "step 2 shows the password box");
  f = J(w.__ledgerBank.fill({ hosts: HOSTS, p: "test-pass" }));
  assert(f.p && f.submitted); await sleep(450);
  assert.strictEqual(w.__step, "pass:test-pass");
  ok("two-step login: user name, Continue, then password, Sign In");

  // wrong site / not https: never fills
  w = page("login-two-step.html", "https://example-cu.test.evil.example/login");
  assert(J(w.__ledgerBank.fill({ hosts: HOSTS, u: "x" })).refused);
  w = page("login-two-step.html", "http://online.example-cu.test/login");
  assert(J(w.__ledgerBank.fill({ hosts: HOSTS, u: "x" })).refused);
  assert.strictEqual(w.document.getElementById("olbId").value, "");
  ok("refuses look-alike hosts and plain http");

  // one-page login with a div button, ZIP box left alone
  w = page("login-one-page.html");
  f = J(w.__ledgerBank.fill({ hosts: HOSTS, u: "test-user", p: "test-pass" }));
  assert(f.u && f.p); await sleep(450);
  assert.strictEqual(w.__clicked, 1);
  assert.strictEqual(w.document.querySelector("input[name=zip]").value, "");
  ok("one-page login with a non-form Log in button");

  // amounts on the accounts page
  w = page("accounts.html", "https://online.example-cu.test/accounts");
  assert.strictEqual(JSON.stringify(w.__ledgerBank._amounts()), "[2418.07,2503.11,10250,-612.4,4387.6]");
  ok("finds the five balances, skips account/routing numbers, rate and promo");

  // teach: tap Checking's current balance and the Visa's balance
  const teach = (win, sel) => {
    win.__ledgerBank.teach(true);
    win.document.querySelector(sel).dispatchEvent(new win.MouseEvent("click", { bubbles: true, cancelable: true }));
    const t = J(win.__ledgerBank.scan({})).taught; win.__ledgerBank.teach(false); return t;
  };
  const chk = teach(w, '[data-acct="1"] .bal-group:nth-child(3) .amount');
  assert.strictEqual(chk.v, 2503.11);
  const sav = teach(w, '[data-acct="2"] sup');
  assert.strictEqual(sav.v, 10250);
  const visa = teach(w, '[data-acct="3"] .bal-group:nth-child(2) .label'); // tapped the label next to it
  assert.strictEqual(visa.v, -612.4);
  assert.strictEqual(w.document.querySelector(".amount").style.outline, "", "outlines removed after teaching");
  ok("tap to teach picks the tapped amount (even a tap on its label)");

  // next visit: new numbers, a new account added on top, one row moved
  let html = here("accounts.html").replace("$2,418.07", "$1,900.00").replace("$2,503.11", "$1,955.25")
    .replace("10,250", "10,400").replace("-$612.40", "-$700.15").replace("$4,387.60", "$4,299.85")
    .replace('<section id="accounts">', '<section id="accounts"><div class="acct-row" data-acct="0"><div class="acct-name">Holiday Club ...5512</div><div class="bal-group"><span class="label">Available balance</span><span class="amount">$75.00</span></div></div>');
  fs.writeFileSync(path.join(__dirname, ".tmp-accounts.html"), html);
  w = page(".tmp-accounts.html", "https://online.example-cu.test/accounts");
  const find = a => { const r = J(w.__ledgerBank.scan({ anchor: a })); if (!r.found) console.log("miss", JSON.stringify(a), JSON.stringify(r)); return r.found || {}; };
  assert.strictEqual(find(chk.anchor).v, 1955.25);
  assert.strictEqual(find(sav.anchor).v, 10400);
  assert.strictEqual(find(visa.anchor).v, -700.15);
  fs.unlinkSync(path.join(__dirname, ".tmp-accounts.html"));
  ok("finds each learned balance again after amounts change and rows shift");

  // a login page has no balance to report
  w = page("login-two-step.html");
  s = J(w.__ledgerBank.scan({ anchor: chk.anchor }));
  assert(!s.found && s.count === 0);
  ok("reports nothing on a page without the balance");

  console.log(`\n${n} passed`);
})().catch(e => { console.error("FAIL", e); process.exit(1); });
