// Releases Ledger in one command: merge into master, test, push, wait for the APK, print its link.
//   node tools/release.mjs             release the branch you're on
//   node tools/release.mjs my-branch   release another branch
//   node tools/release.mjs --dry-run   merge and test only, change nothing on GitHub
//
// The merge and tests happen in a temporary copy, so your own files aren't touched and nothing
// reaches master unless every check passes. GitHub's "Debug APK" workflow builds and publishes.
// From a phone: Actions tab > Release Ledger > Run workflow, which runs this same script.
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";

const HERE = path.join(path.dirname(fileURLToPath(import.meta.url)), "..");
const BUILD = "debug-apk.yml";
const CI = process.env.GITHUB_ACTIONS === "true";
const args = process.argv.slice(2);
const dry = args.includes("--dry-run");
const EVERY = +(process.env.LEDGER_POLL_MS || 15000), TRIES = 80; // up to 20 minutes per build
const unknown = args.filter(a => a.startsWith("-") && a !== "--dry-run");
if (unknown.length) { console.error("Don't know " + unknown.join(" ")); process.exit(2); }

let copy = "";
class Stop extends Error {}
const stop = m => { throw new Stop(m); };
const say = m => console.log("- " + m);
const wait = () => new Promise(r => setTimeout(r, EVERY));

try { await release(); }
catch (e) { if (!(e instanceof Stop)) throw e; console.error("\nNot released. " + e.message); process.exitCode = 1; }
finally {
  if (copy) {
    tryGit(HERE, "worktree", "remove", "--force", copy);
    fs.rmSync(path.dirname(copy), { recursive: true, force: true });
    tryGit(HERE, "worktree", "prune");
  }
}

async function release() {
  const branch = args.find(a => !a.startsWith("-")) || git(HERE, "rev-parse", "--abbrev-ref", "HEAD");
  if (branch === "HEAD") stop("You're not on a branch. Name one: node tools/release.mjs my-branch");
  if (!tryGit(HERE, "check-ref-format", "--branch", branch).ok) stop(`"${branch}" isn't a branch name.`);
  const onIt = tryGit(HERE, "rev-parse", "--abbrev-ref", "HEAD").out === branch;
  if (onIt && git(HERE, "status", "--porcelain", "--untracked-files=no")) stop("You have changes that aren't committed. Commit them first.");

  if (git(HERE, "rev-parse", "--is-shallow-repository") === "true") git(HERE, "fetch", "--quiet", "--unshallow", "origin");
  git(HERE, "fetch", "--quiet", "origin", "+refs/heads/*:refs/remotes/origin/*");
  const has = ref => tryGit(HERE, "rev-parse", "--verify", "--quiet", ref + "^{commit}").ok;
  const mine = "refs/heads/" + branch, theirs = "refs/remotes/origin/" + branch, master = "refs/remotes/origin/master";
  if (!has(mine) && !has(theirs)) stop(`There's no branch called ${branch}.`);
  const from = has(mine) ? mine : theirs;
  if (has(mine) && has(theirs) && !isIn(theirs, mine)) stop(`GitHub's ${branch} has commits this copy doesn't. Run git pull first.`);

  // merge in a temporary copy of master
  copy = path.join(fs.mkdtempSync(path.join(os.tmpdir(), "ledger-release-")), "ledger");
  git(HERE, "worktree", "add", "--quiet", "--detach", copy, master);
  if (isIn(from, master)) say(`master already has everything in ${branch}`);
  else if (tryGit(copy, "merge", "--quiet", "--ff-only", from).ok) say(`Merged ${branch}`);
  else {
    const who = tryGit(copy, "config", "user.email").ok ? [] : ["-c", "user.name=github-actions[bot]", "-c", "user.email=41898282+github-actions[bot]@users.noreply.github.com"];
    if (!tryGit(copy, ...who, "merge", "--quiet", "--no-edit", "-m", `Merge ${branch}`, from).ok) {
      const files = tryGit(copy, "diff", "--name-only", "--diff-filter=U").out;
      stop(`${branch} and master both changed the same lines${files ? " in " + files.split("\n").join(", ") : ""}. Merge master into ${branch}, fix those, then run this again.`);
    }
    say(`Merged ${branch} with newer work on master`);
  }

  // test exactly what would be released
  const sha = git(copy, "rev-parse", "HEAD");
  say("Running the checks");
  const checks = path.join(copy, "tools/check.mjs");
  if (!fs.existsSync(checks)) stop("tools/check.mjs is missing from the merged code.");
  if (spawnSync(process.execPath, [checks], { cwd: copy, stdio: "inherit" }).status !== 0) stop("A check failed, so master wasn't touched.");

  const fresh = sha !== git(HERE, "rev-parse", master);
  if (dry) { say(fresh ? `Dry run: ${sha.slice(0, 7)} is ready, nothing was pushed` : "Dry run: nothing new to push"); return; }

  if (fresh) {
    // Android code can pass every check here and still not compile. Prove it on the branch before master.
    const native = git(copy, "diff", "--name-only", master, "HEAD").split("\n")
      .filter(f => /^(app|gradle)\/|\.gradle\.kts$|^gradle/.test(f) && !f.startsWith("app/src/main/assets/"));
    if (native.length) {
      say("Android code changed, so it's test-built before it goes to master");
      const trial = sha === git(HERE, "rev-parse", from) ? branch : `${branch}-merged`;
      const known = await findRun(sha, trial);
      if (!known) { push(sha, trial); if (CI) await api("POST", `actions/workflows/${BUILD}/dispatches`, { ref: trial }); }
      await built(sha, trial);
      if (!known && trial !== branch) tryGit(copy, "push", "--quiet", "origin", "--delete", trial);
    }
    push(sha, "master");
    say(`master is now ${sha.slice(0, 7)}`);
    if (CI) await api("POST", `actions/workflows/${BUILD}/dispatches`, { ref: "master" }); // GitHub doesn't start builds for its own pushes
  }

  const run = await built(sha, "master");
  let rel = null;
  try { rel = await api("GET", `releases/tags/debug-${run.run_number}`); } catch { /* said below */ }
  if (!rel?.html_url) stop(`Build ${run.run_number} worked but published no release: ${run.html_url}`);
  console.log(`\nLedger build ${run.run_number} is ready: ${rel.html_url}`);
  if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, `## [Get Ledger build ${run.run_number}](${rel.html_url})\n`);
}

function push(sha, to) {
  const r = tryGit(copy, "push", "--quiet", "origin", `${sha}:refs/heads/${to}`);
  if (!r.ok) stop(`GitHub didn't take the push to ${to}:\n${r.err}`);
}
async function findRun(sha, ref) {
  const r = await api("GET", `actions/workflows/${BUILD}/runs?head_sha=${sha}&branch=${encodeURIComponent(ref)}&per_page=1`);
  return r.workflow_runs?.[0] || null;
}
async function built(sha, ref) {
  let told = false, misses = 0;
  for (let i = 0; i < TRIES; i++) {
    let run = null;
    try { run = await findRun(sha, ref); misses = 0; }
    catch (e) { if (++misses > 4) throw e; await wait(); continue; } // one dropped connection isn't a failed build
    if (run && !told) { say(`Build ${run.run_number} is running: ${run.html_url}`); told = true; }
    if (run?.status === "completed") {
      if (run.conclusion !== "success") stop(`Build ${run.run_number} ended as ${run.conclusion}: ${run.html_url}`);
      return run;
    }
    if (!run && i === 12) stop(`GitHub hasn't started a build for ${sha.slice(0, 7)} on ${ref}. Check the Actions tab.`);
    await wait();
  }
  stop("The build is taking too long. Check the Actions tab.");
}

function isIn(a, b) { return tryGit(HERE, "merge-base", "--is-ancestor", a, b).ok; }
function tryGit(cwd, ...a) {
  const r = spawnSync("git", a, { cwd, encoding: "utf8" });
  return { ok: r.status === 0, out: (r.stdout || "").trim(), err: (r.stderr || String(r.error || "")).trim() };
}
function git(cwd, ...a) {
  const r = tryGit(cwd, ...a);
  if (!r.ok) stop(`git ${a[0]} failed:\n${r.err}`);
  return r.out;
}
// The GitHub command line tool when it's there and signed in, otherwise plain web requests. The repo is
// public, so watching a build needs no sign-in. Only the phone button starts builds, and that has a token.
async function api(method, route, body) {
  const slug = git(HERE, "remote", "get-url", "origin").replace(/\.git$/, "").split(/[/:]/).slice(-2).join("/");
  const url = `repos/${slug}/${route}`;
  const cmd = process.env.LEDGER_GH ? [process.execPath, process.env.LEDGER_GH] : ["gh"];
  const r = spawnSync(cmd[0], [...cmd.slice(1), "api", "-X", method, url, ...(body ? ["--input", "-"] : [])],
    { encoding: "utf8", input: body ? JSON.stringify(body) : undefined });
  if (r.status === 0) return r.stdout.trim() ? JSON.parse(r.stdout) : {};
  const token = process.env.GH_TOKEN || process.env.GITHUB_TOKEN;
  let res;
  try {
    res = await fetch("https://api.github.com/" + url, { method, body: body && JSON.stringify(body),
      headers: { accept: "application/vnd.github+json", "user-agent": "ledger-release", ...(token ? { authorization: "Bearer " + token } : {}) } });
  } catch (e) { stop(`Couldn't reach GitHub: ${e.message}\n${r.stderr || ""}`); }
  if (!res.ok) stop(`GitHub answered ${res.status} for ${route}`);
  const text = await res.text();
  return text ? JSON.parse(text) : {};
}
