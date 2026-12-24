# Auto update balances: tests

Fake bank pages (`login-two-step.html`, `login-one-page.html`, `accounts.html`) for testing
Ledger's auto update without a real bank. "Example Credit Union" and every number in them are made up.

- `test-bankpage.js`: the script that runs inside the bank page (`app/src/main/assets/bank/bankpage.js`):
  fills logins only on the saved https site, finds amounts, learns a tapped balance and finds it again.
- `test-ledger-page.js`: the Ledger page side (turn on/off, Update all, applying results) with a fake bridge.

```
npm install jsdom          # once, somewhere on NODE_PATH
node tools/bank-test/test-bankpage.js
node tools/bank-test/test-ledger-page.js
node tools/bank-test/test-autopay.js
node tools/bank-test/test-plan-rebalance.js
node tools/bank-test/test-card-payment.js
node tools/bank-test/test-receipt-scan.js
```

Never put a real login, bank page or balance in this folder: the repo is public.
