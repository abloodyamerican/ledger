# Paystub reader tests

Checks the paystub reader inside the real `ledger.html` in about 10 seconds, with no phone and no APK. It needs only Node.

```
node tools/paystub-test/check.mjs          # every case
node tools/paystub-test/check.mjs tilt     # only cases with "tilt" in the name
node tools/paystub-test/check.mjs sweep    # misread every digit once: a wrong "fix" fails
node tools/paystub-test/check.mjs --read FILE   # show what the reader makes of a stub
```

## Adding a case

1. `stubs/*.txt` are stubs drawn as plain text. Columns line up where you draw them, and two or more spaces separate two pieces of text. Reuse one, or draw a new layout with its right answers under `expected` in `cases.json`.
2. Add a line to `cases` in `cases.json` with what went wrong in the photo:

| `photo` | What it does |
|---|---|
| `"misread": [["3.98","3.38"]]` | the phone read one thing as another |
| `"slide": [["11/20/2026", 1]]` | a value slid down one row (`-1` is up) |
| `"drop": ["CURRENT"]` | text cut off or missed |
| `"pages": [[1,20],[14,40]]` | two photos, showing these rows |
| `"copy": true` | the whole stub printed twice on one page |
| `"turn": 90` | photo saved sideways |
| `"tilt": 2`, `"curl": 22`, `"fan": 22` | crooked photo, curled paper, phone held at an angle |

- `expect` lists only what should differ from the stub's normal answers.
- `sheet` with `saved` checks the filled-in paystub sheet instead, including matching to saved lines.
- `gap` marks something the reader is known to miss. It's reported but doesn't fail the run. Remove it once fixed.

## Teaching (templates)

`node tools/paystub-test/teach.mjs` taps fields on a made-up stub the way a person would, saves the template, restarts the app and scans the next stub. `odd-words` and `side-by-side` are taught; the `-moved` stubs are the same employers after lines, columns and tables moved.

## Real paystubs

The repo is public, so never put a real one here. To look at one, save its text in `private/` (git ignores that folder) and use `--read`. The app's "Copy recognised text" button keeps the rows but not the exact column positions, so line the columns up by hand first.
