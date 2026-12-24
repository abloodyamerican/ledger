# Ledger

A personal finance tracker for Android. Your data stays on your phone. It's a single HTML/JS app (`app/src/main/assets/ledger.html`) running in a native Android WebView wrapper.

## Features

- **Budget:** bills, categories, accounts, a minimum to keep in each account, and a monthly cycle with past months and undo/redo.
- **Debt payoff:** highest rate first by default, or cards over your usage target first, or smallest first. Add what extra you can pay and see the payoff month and total interest. "Don't pay early" keeps a debt on its own schedule.
- **Extra this month:** what your cash can spare after bills, recurring deposits, budgets and set-aside money, shown on Debt and Investments.
- **Recurring deposits:** scheduled moves to an account or investment. They come out of Safe till payday before they leave, and you're warned if they'd run the account too low.
- **Paid early:** mark a paycheck as in (Budget tab) and it stops counting as still to come, while the next payday keeps its date. Parts can arrive on different days, and it can be undone.
- **Paycheck splits:** set the percents your direct deposit uses, and how an account divides up its own share. One amount then updates every account, to the cent.
- **Archived jobs:** still count for what they paid you this year, then drop off in January.
- **Annual bills:** with a date, with no date, or optional with a separate total.
- **Late bills:** a bill left unpaid when a month closes stays on the list until you say what happened to it.
- **Paystubs:** enter stubs by hand or scan a photo or PDF (on-device OCR) to fill earnings, taxes and deductions.
- **Receipts:** scan a receipt into an expense, and Ledger learns each merchant's category.
- **Overspend carryover:** at month rollover, roll an overspent category into next month or spread it over 2 to 12 months.
- **Budgets that follow accounts:** turn on "Budget follows an account" on a spending category and pick a main account, plus backups in order. What's left in the budget is what's left in the first account that still has money (bank: balance minus keep-at-least; card: limit minus debt). Several categories can share one account. Synced budgets reset to the account each month, never carry overspending, and count only what they spent in your monthly totals.
- **Budget snapshot:** writes `ledger-budget.md` and `ledger-budget.json` to a folder you pick, such as a Google Drive folder, for notes apps or other tools.
- **Auto balance update (opt-in):**
  - *Website:* Ledger opens the account's site in its own browser, fills your saved login and reads the balance. You tap the balance once to teach it where to look. Texted codes and security questions are supported.
  - *App:* if the account's link opens an app, an accessibility service reads the balance from the app's screen, and a floating Read now button lets you read it yourself.
  - Logins are encrypted on the device, unlocked with your fingerprint or PIN, excluded from backups, and only filled on the account's own site.

## Install

Every push to `master` publishes a signed debug build on the [Releases](../../releases) page. On your phone, download the latest `ledger-debug-N.apk` and open it. Allow installs from your browser if Android asks. Installing over an older build keeps your data.

## Build

Requirements: JDK 21 and the Android SDK (min SDK 24).

```
./gradlew assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`.

`ledger-blank.html` is a copy of the app with empty storage, for previewing in a desktop browser.

## Tests

```
node tools/check.mjs
```

runs every check: `ledger-blank.html` matches the app, the paystub reader (`tools/paystub-test`), the release script, and the page tests in `tools/bank-test`. Only the page tests need a package (`npm install jsdom`); without it they're skipped and listed as skipped. GitHub runs the same command before each build, and a failure stops the build.

All test data is made up.

## Release

```
node tools/release.mjs             # the branch you're on
node tools/release.mjs --dry-run   # merge and test only, push nothing
```

It merges the branch with `master` in a temporary copy, runs the checks, pushes `master`, waits for the build and prints the download link. If anything fails, `master` stays as it was. Changes to Android code are test-built on their branch first.

From a phone: **Actions > Release Ledger > Run workflow**, then type the branch name. A branch that changes files in `.github/workflows` has to be released with the command, because GitHub doesn't let the button do that.
