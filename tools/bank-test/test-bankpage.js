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

  // a finger tap on a phone: touchstart is swallowed, so no click ever comes; the lift must pick
  const touchTeach = (win, sel, kinds) => {
    win.__ledgerBank.teach(true);
    const el = win.document.querySelector(sel);
    let pageSaw = 0; win.document.body.addEventListener("click", () => pageSaw++);
    kinds.forEach(k => {
      const e = new win.Event(k, { bubbles: true, cancelable: true });
      if (k.startsWith("touch")) Object.defineProperty(e, "changedTouches", { value: [{ clientX: 0, clientY: 0 }] });
      el.dispatchEvent(e);
      if (k === "touchstart") assert(e.defaultPrevented, "page doesn't get the press while teaching");
    });
    const t = J(win.__ledgerBank.scan({})).taught; win.__ledgerBank.teach(false);
    assert.strictEqual(pageSaw, 0, "page's own handlers never ran");
    return t;
  };
  const tChk = touchTeach(w, '[data-acct="1"] .bal-group:nth-child(3) .amount', ["touchstart", "touchend"]);
  assert(tChk && !tChk.miss && tChk.v === chk.v, "touch tap picked the same amount as a click");
  const pVisa = touchTeach(w, '[data-acct="3"] .bal-group:nth-child(2) .label', ["pointerdown", "pointerup", "click"]);
  assert(pVisa && pVisa.v === visa.v, "pointer tap picked once");
  ok("tap to teach works with a finger (touch or pointer, no click)");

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

  // home page: no login boxes; Ledger presses Sign in, then "Sign in with Member Access" (not the app one)
  w = page("home-signin.html", "https://example-cu.test/");
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(!s.pw && !s.user && !s.otp, "home has no login boxes: " + JSON.stringify(s));
  assert.strictEqual(s.signin, "Sign in");
  assert(J(w.__ledgerBank.signin({ hosts: HOSTS })).clicked); await sleep(150);
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert.strictEqual(s.signin, "Sign in with Member Access");
  assert(J(w.__ledgerBank.signin({ hosts: HOSTS })).clicked); await sleep(150);
  assert.strictEqual(w.__went, "web");
  w = page("home-signin.html", "https://example-cu.test.evil.example/");
  assert(J(w.__ledgerBank.signin({ hosts: HOSTS })).refused);
  ok("gets from a home page to the sign-in page, skipping the mobile-app button");

  // a login on a subdomain of the saved site is allowed
  w = page("login-one-page.html", "https://login.example-cu.test/signin");
  assert(J(w.__ledgerBank.scan({ hosts: HOSTS })).hostOk);
  ok("allows the login on a subdomain of the account's site");

  // passcode step: seen as a passcode page, never filled with the user name
  w = page("otp.html", "https://login.example-cu.test/mfa");
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(s.otp && !s.user && !s.pw && !s.signin, JSON.stringify(s));
  ok("spots the one-time passcode step and leaves it to you");

  // dashboard with several accounts: pick each by its last 4 digits
  w = page("dashboard.html", "https://login.example-cu.test/dashboard");
  const by = l4 => J(w.__ledgerBank.scan({ hosts: HOSTS, last4: l4 }));
  s = by("1111"); assert(s.l4seen && s.found && s.found.v === 812.4 && !s.otp, JSON.stringify(s));
  assert.strictEqual(by("2222").found.v, 300.05);
  assert.strictEqual(by("3333").found.v, 1204.77, "card: current balance, not available credit");
  assert.strictEqual(by("4444").found.v, 51);
  s = by("9999"); assert(!s.l4seen && !s.found);
  assert(!by("1111").signin, "no sign-in button on the signed-in page");
  ok("reads each account's balance by its last 4 digits on a multi-account page");

  // a learned spot still picks the other amount in the same row when asked to
  const avail = teach(w, '[href="/a/3"] .amt:nth-child(4) .v');
  assert.strictEqual(avail.v, 3795.23);
  assert.strictEqual(J(w.__ledgerBank.scan({ hosts: HOSTS, last4: "3333", anchor: avail.anchor })).found.v, 3795.23);
  ok("a tap-taught spot wins inside the matched row");

  // passcode: ask the site to text it (text, not voice), then type the code and press Verify
  w = page("otp-send.html", "https://login.example-cu.test/mfa");
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(s.otp && !s.otpField, JSON.stringify(s));
  assert(J(w.__ledgerBank.otpSend({ hosts: HOSTS })).sent); await sleep(400);
  assert.strictEqual(w.__sent, "sms");
  w = page("otp.html", "https://login.example-cu.test/mfa");
  let pressed = 0; w.document.querySelectorAll("button")[1].addEventListener("click", () => pressed++);
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(s.otp && s.otpField);
  assert(J(w.__ledgerBank.otpFill({ hosts: HOSTS, code: "482913" })).filled); await sleep(400);
  assert.strictEqual(w.document.getElementById("pc").value, "482913"); assert.strictEqual(pressed, 1, "pressed Verify passcode");
  w = page("otp.html", "https://example-cu.test.evil.example/mfa");
  assert(!J(w.__ledgerBank.otpFill({ hosts: HOSTS, code: "482913" })).filled);
  ok("sends the passcode by text, fills it and presses Verify, only on the bank's site");

  // security question: read the question, fill only the answer box (not as a password)
  w = page("question.html", "https://login.example-cu.test/challenge");
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(s.sq && s.sq.q === "What was the name of your first pet?" && !s.pw && !s.user && !s.otp, JSON.stringify(s));
  assert(!J(w.__ledgerBank.fill({ hosts: HOSTS, u: "u", p: "p" })).p, "never types the password into the answer box");
  assert(J(w.__ledgerBank.answer({ hosts: HOSTS, a: "Rex" })).filled); await sleep(450);
  assert.strictEqual(w.__answered, "Rex");
  ok("reads a security question and fills the saved answer");

  // phone/email + texted code, no password
  w = page("phone-login.html", "https://login.example-cu.test/login");
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(s.user && !s.pw && !s.otp, "step 1 is the phone box, not the code step: " + JSON.stringify(s));
  let f2 = J(w.__ledgerBank.fill({ hosts: HOSTS, u: "5550100" }));
  assert(f2.u && f2.submitted); await sleep(450);
  assert.strictEqual(w.__id, "5550100");
  s = J(w.__ledgerBank.scan({ hosts: HOSTS }));
  assert(s.otp && s.otpField && !s.user && !s.pw, "step 2 is the code step: " + JSON.stringify(s));
  assert(J(w.__ledgerBank.otpFill({ hosts: HOSTS, code: "135790" })).filled); await sleep(450);
  assert.strictEqual(w.__code, "135790");
  ok("signs in with a phone number and a texted code, no password");

  console.log(`\n${n} passed`);
})().catch(e => { console.error("FAIL", e); process.exit(1); });
