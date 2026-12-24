# Ledger

- **Release** with `node tools/release.mjs` (it merges, tests, builds and prints the link). Don't do those steps by hand.
- **Test** with `node tools/check.mjs`. After editing `ledger.html`, add `--fix` to refresh `ledger-blank.html`.
- **Money math changes** (totals, payoff, Safe till payday, month change, annual bills, extra this month, recurring deposits, paychecks marked in, splits): add a check to `tools/money-test` first.
- **Paystub reader fixes:** add a failing case to `tools/paystub-test` first, fix until it passes, then release once. Don't build an APK to try a guess.
- This repo is public. Use made-up names, numbers and account digits only, on every branch.
