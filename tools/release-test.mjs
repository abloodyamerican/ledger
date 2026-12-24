// Tests tools/release.mjs on throwaway repositories, with a pretend GitHub. Nothing leaves this computer.
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import assert from "node:assert";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";

const SCRIPT = path.join(path.dirname(fileURLToPath(import.meta.url)), "release.mjs");
const dir = fs.mkdtempSync(path.join(os.tmpdir(), "ledger-release-test-"));
process.on("exit", () => fs.rmSync(dir, { recursive: true, force: true }));

// the pretend GitHub: build 7 exists for a commit once the pretend server's branch points at it
const GH = path.join(dir, "gh.mjs");
fs.writeFileSync(GH, `import { spawnSync } from "node:child_process"; import fs from "node:fs";
const url = process.argv[5], method = process.argv[4], q = new URL("http://x/" + url).searchParams;
fs.appendFileSync(process.env.FAKE_LOG, method + " " + url.replace(/head_sha=\\w+/, "head_sha=X") + "\\n");
if (method === "POST") process.exit(0);
if (url.includes("/runs?")) {
  const at = spawnSync("git", ["-C", process.env.FAKE_SERVER, "rev-parse", "refs/heads/" + q.get("branch")], { encoding: "utf8" }).stdout.trim();
  const bad = process.env.FAKE_FAIL === q.get("branch");
  console.log(JSON.stringify({ workflow_runs: at === q.get("head_sha") ? [{ run_number: 7, status: "completed", conclusion: bad ? "failure" : "success", html_url: "https://example.test/run/7" }] : [] }));
} else console.log(JSON.stringify({ html_url: "https://example.test/" + url.split("/").pop() }));
`);

let n = 0;
function repo() {
  const home = path.join(dir, String(++n)), server = path.join(home, "me/ledger.git"), work = path.join(home, "work");
  fs.mkdirSync(home);
  const git = (...a) => {
    const r = spawnSync("git", ["-C", work, ...a], { encoding: "utf8" });
    assert.strictEqual(r.status, 0, "git " + a.join(" ") + "\n" + r.stderr);
    return r.stdout.trim();
  };
  spawnSync("git", ["init", "--quiet", "--bare", "-b", "master", server]);
  spawnSync("git", ["init", "--quiet", "-b", "master", work]);
  git("config", "user.name", "Test"); git("config", "user.email", "test@example.test"); git("config", "core.autocrlf", "false");
  git("config", "commit.gpgsign", "false"); git("remote", "add", "origin", server);
  const write = (f, t) => { fs.mkdirSync(path.dirname(path.join(work, f)), { recursive: true }); fs.writeFileSync(path.join(work, f), t); };
  const commit = (m, files) => { for (const [f, t] of Object.entries(files)) write(f, t); git("add", "-A"); git("commit", "--quiet", "-m", m); return git("rev-parse", "HEAD"); };
  commit("start", { "tools/release.mjs": fs.readFileSync(SCRIPT, "utf8"), "page.html": "one\ntwo\nthree\n",
    "tools/check.mjs": `import fs from "node:fs"; process.exit(fs.readFileSync("page.html","utf8").includes("BROKEN") ? 1 : 0);` });
  git("push", "--quiet", "origin", "master");
  const log = path.join(home, "log"); fs.writeFileSync(log, "");
  return {
    git, write, commit, log: () => fs.readFileSync(log, "utf8"),
    server: ref => spawnSync("git", ["-C", server, "rev-parse", "--verify", "--quiet", "refs/heads/" + ref], { encoding: "utf8" }).stdout.trim(),
    release(args = [], env = {}) {
      const r = spawnSync(process.execPath, [path.join(work, "tools/release.mjs"), ...args], { cwd: work, encoding: "utf8",
        env: { ...process.env, GITHUB_ACTIONS: "", GITHUB_STEP_SUMMARY: "", LEDGER_GH: GH, LEDGER_POLL_MS: "1", FAKE_SERVER: server, FAKE_LOG: log, ...env } });
      assert.strictEqual(git("worktree", "list").split("\n").length, 1, "the temporary copy is gone");
      return { code: r.status, all: r.stdout + r.stderr };
    },
  };
}
const test = (name, fn) => { fn(repo()); console.log("ok    " + name); };
const has = (r, text) => assert(r.all.includes(text), `expected "${text}" in:\n${r.all}`);

test("releases a branch and prints the link", r => {
  r.git("checkout", "--quiet", "-b", "fix"); const sha = r.commit("fix", { "page.html": "one\ntwo\nTHREE\n" });
  const x = r.release();
  assert.strictEqual(x.code, 0, x.all); has(x, "Ledger build 7 is ready: https://example.test/debug-7");
  assert.strictEqual(r.server("master"), sha); assert.strictEqual(r.server("fix"), "", "page-only change needs no trial build");
});
test("dry run pushes nothing", r => {
  const before = r.server("master"); r.git("checkout", "--quiet", "-b", "fix"); r.commit("fix", { "page.html": "x\n" });
  const x = r.release(["--dry-run"]);
  assert.strictEqual(x.code, 0, x.all); has(x, "nothing was pushed"); assert.strictEqual(r.server("master"), before);
});
test("a failed check keeps master as it was", r => {
  const before = r.server("master"); r.git("checkout", "--quiet", "-b", "fix"); r.commit("fix", { "page.html": "BROKEN\n" });
  const x = r.release();
  assert.strictEqual(x.code, 1); has(x, "A check failed, so master wasn't touched"); assert.strictEqual(r.server("master"), before);
});
test("uncommitted changes stop it", r => {
  r.git("checkout", "--quiet", "-b", "fix"); r.write("page.html", "x\n");
  const x = r.release(); assert.strictEqual(x.code, 1); has(x, "aren't committed");
});
test("merges with newer work on master", r => {
  r.git("checkout", "--quiet", "-b", "fix"); r.commit("fix", { "page.html": "one\ntwo\nTHREE\n" });
  r.git("checkout", "--quiet", "master"); const newer = r.commit("other", { "other.txt": "x\n" }); r.git("push", "--quiet", "origin", "master");
  const x = r.release(["fix"]); assert.strictEqual(x.code, 0, x.all); has(x, "with newer work on master");
  r.git("fetch", "--quiet", "origin"); r.git("merge-base", "--is-ancestor", newer, "origin/master"); r.git("merge-base", "--is-ancestor", "fix", "origin/master");
});
test("a clash with master is named and stops it", r => {
  r.git("checkout", "--quiet", "-b", "fix"); r.commit("fix", { "page.html": "mine\ntwo\nthree\n" });
  r.git("checkout", "--quiet", "master"); const top = r.commit("other", { "page.html": "yours\ntwo\nthree\n" }); r.git("push", "--quiet", "origin", "master");
  const x = r.release(["fix"]); assert.strictEqual(x.code, 1); has(x, "both changed the same lines in page.html"); assert.strictEqual(r.server("master"), top);
});
test("Android code is test-built on its branch first", r => {
  r.git("checkout", "--quiet", "-b", "java"); const sha = r.commit("java", { "app/src/main/java/A.java": "class A {}\n" });
  const x = r.release(); assert.strictEqual(x.code, 0, x.all); has(x, "test-built"); assert.strictEqual(r.server("java"), sha); assert.strictEqual(r.server("master"), sha);
});
test("Android code that doesn't build never reaches master", r => {
  const before = r.server("master"); r.git("checkout", "--quiet", "-b", "java"); r.commit("java", { "app/src/main/java/A.java": "class {\n" });
  const x = r.release([], { FAKE_FAIL: "java" }); assert.strictEqual(x.code, 1); has(x, "ended as failure"); assert.strictEqual(r.server("master"), before);
});
test("from the phone button, it asks GitHub to start the build", r => {
  r.git("checkout", "--quiet", "-b", "fix"); r.commit("fix", { "page.html": "x\n" }); r.git("push", "--quiet", "origin", "fix");
  r.git("checkout", "--quiet", "master"); r.git("branch", "--quiet", "-D", "fix");
  const x = r.release(["fix"], { GITHUB_ACTIONS: "true" }); assert.strictEqual(x.code, 0, x.all); assert(/^POST .*debug-apk\.yml\/dispatches$/m.test(r.log()), r.log());
});
test("an unknown branch and a branch-shaped option are refused", r => {
  has(r.release(["nope"]), "There's no branch called nope"); assert.strictEqual(r.release(["--force"]).code, 2);
});
console.log("\nrelease script tests passed");
