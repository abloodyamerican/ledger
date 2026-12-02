package com.max.ledger;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.UserNotAuthenticatedException;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The "Auto update" screen: opens each account's site, signs in with the saved login, and
 * reads the balance from the page. The first time (or when you ask to re-teach), you tap the
 * balance once so Ledger learns where it sits.
 *
 * Runs in its own process (":bank") with its own WebView data folder, so bank cookies stay
 * apart from Ledger's page and out of backups. The bank page gets no bridge into Ledger;
 * this screen only reads what bankpage.js reports. Screenshots of it are blocked.
 *
 * Intent: mode = setup | run | forget, items = [{key,url,name}], teach = re-learn the balance.
 * Result: "result" = {mode, results:[{key, ok, amount, msg, taught}]}.
 */
public class BankSyncActivity extends Activity {

    static final String MODE = "mode", ITEMS = "items", TEACH = "teach", RESULT = "result";
    private static final int AUTH_REQ = 70;
    private static final long TICK_MS = 1200, SUBMIT_GAP_MS = 4500;
    private static boolean dataDirSet = false;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private BankStore store;
    private String mode;
    private final List<JSONObject> items = new ArrayList<>();
    private boolean forceTeachAll;
    private final JSONArray results = new JSONArray();
    private final Map<String, String[]> creds = new HashMap<>(); // login id -> {user, pass}; memory only
    private Runnable afterAuth, authFailed;

    // views
    private WebView wv;
    private TextView title, status;
    private Button teachBtn, trustBtn, skipBtn;

    // the account being worked on
    private int idx = -1;
    private String key, name, kind;
    private JSONObject acct;
    private boolean teachMode, forceTeach, paused, finished, triedPage;
    private int userTries, passTries;
    private long lastSubmit, lastLoginSeen, pageStart;
    private String lastHost = "";
    private String script;
    private final Runnable tick = this::tick;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // our own WebView folder (app_webview_bank): bank cookies never mix with Ledger's page
        if (!dataDirSet && Build.VERSION.SDK_INT >= 28) {
            try { WebView.setDataDirectorySuffix("bank"); } catch (Exception ignored) {}
            dataDirSet = true;
        }
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);
        store = new BankStore(this);
        Intent in = getIntent();
        mode = in.getStringExtra(MODE);
        forceTeachAll = in.getBooleanExtra(TEACH, false);
        try {
            JSONArray a = new JSONArray(in.getStringExtra(ITEMS));
            for (int i = 0; i < a.length(); i++) items.add(a.getJSONObject(i));
        } catch (Exception ignored) {}
        if (mode == null || items.isEmpty()) { done(); return; }

        if ("forget".equals(mode)) { forgetAll(); return; }

        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isDeviceSecure()) {
            failAll("Set a screen lock (PIN, pattern, password or fingerprint) on the phone first. Ledger uses it to lock your saved logins.");
            done();
            return;
        }
        buildUi();
        script = readAsset("bank/bankpage.js");
        if ("setup".equals(mode)) setupFirst();
        else unlockThenStart();
    }

    // ---------- forget ----------
    private void forgetAll() {
        CookieManager cm = CookieManager.getInstance();
        for (JSONObject it : items) {
            String k = it.optString("key");
            JSONObject a = store.account(k);
            store.forget(k);
            if (a != null && !store.hostInUse(a.optString("host"))) clearCookies(cm, a);
            put(k, false, 0, "Turned off", false);
        }
        if (!store.anyAccounts()) {
            cm.removeAllCookies(null);
            WebStorage.getInstance().deleteAllData();
            BankStore.dropKey();
        }
        cm.flush();
        done();
    }

    private static void clearCookies(CookieManager cm, JSONObject a) {
        JSONArray hosts = BankStore.hostsOf(a);
        for (int i = 0; i < hosts.length(); i++) {
            String h = hosts.optString(i);
            for (String host : new String[]{h, "www." + h}) {
                String url = "https://" + host;
                String all = cm.getCookie(url);
                if (all == null) continue;
                for (String c : all.split(";")) {
                    String n = c.split("=", 2)[0].trim();
                    if (n.isEmpty()) continue;
                    cm.setCookie(url, n + "=; Max-Age=0; Path=/");
                    cm.setCookie(url, n + "=; Max-Age=0; Path=/; Domain=" + h);
                }
            }
        }
    }

    // ---------- setup: save a login for a new account ----------
    private void setupFirst() {
        JSONObject it = items.get(0);
        String k = it.optString("key"), url = BankStore.httpsUrl(it.optString("url"));
        String site = url == null ? null : BankStore.siteOf(url);
        if (site == null) { put(k, false, 0, "Add the account's site link (like yourbank.com) first.", false); done(); return; }
        JSONObject a = store.account(k);
        if (a == null) a = new JSONObject();
        try {
            a.put("url", url).put("host", site);
            if (!site.equals(a.optString("host"))) { a.remove("anchor"); a.remove("pageUrl"); a.remove("hosts"); }
        } catch (Exception ignored) {}
        store.putAccount(k, a);
        forceTeachAll = true;
        final JSONObject acctF = a;
        String other = store.loginForHost(site);
        if (other != null && !other.equals(a.optString("lid"))) {
            new AlertDialog.Builder(this)
                    .setTitle("Use your saved " + site + " login?")
                    .setMessage("Another account already has a login saved for " + site + ".")
                    .setPositiveButton("Use it", (d, w) -> {
                        try { acctF.put("lid", other); } catch (Exception ignored) {}
                        store.putAccount(k, acctF);
                        unlockThenStart();
                    })
                    .setNegativeButton("Enter another", (d, w) -> unlockThenStart())
                    .setCancelable(false)
                    .show();
        } else {
            unlockThenStart();
        }
    }

    // ---------- unlock once, read every login this run needs ----------
    private void unlockThenStart() {
        final List<String> lids = new ArrayList<>();
        for (JSONObject it : items) {
            JSONObject a = store.account(it.optString("key"));
            String lid = a == null ? "" : a.optString("lid", "");
            if (store.hasLogin(lid) && !lids.contains(lid)) lids.add(lid);
        }
        if (lids.isEmpty()) { next(); return; }
        authenticate("Unlock your saved bank logins", () -> {
            try {
                for (String lid : lids) {
                    String[] c = store.readLogin(lid);
                    if (c != null) creds.put(lid, c);
                }
            } catch (UserNotAuthenticatedException e) {
                failAll("Ledger couldn't unlock your saved logins. Try again.");
                done();
                return;
            } catch (Exception e) {
                // the phone's lock-screen key was reset: the saved logins can't be read any more
                store.dropAllLogins();
                creds.clear();
                toast("Your saved bank logins were cleared after a lock-screen change. Enter them again.");
            }
            next();
        }, () -> { failAll("Unlock cancelled."); done(); });
    }

    private void authenticate(String why, Runnable ok, Runnable fail) {
        afterAuth = ok;
        authFailed = fail;
        authError = "";
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                BiometricPrompt p = new BiometricPrompt.Builder(this)
                        .setTitle(why)
                        .setSubtitle("Ledger")
                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                                | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                        .build();
                p.authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) { authDone(true); }
                    @Override public void onAuthenticationError(int code, CharSequence msg) {
                        authError = msg == null ? ("error " + code) : msg.toString();
                        authDone(false);
                    }
                });
                return;
            } catch (Exception e) {
                // fingerprint prompt not available here: fall back to the phone's own lock screen
            }
        }
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            @SuppressWarnings("deprecation")
            Intent i = km == null ? null : km.createConfirmDeviceCredentialIntent(why, "Ledger");
            if (i == null) { authDone(true); return; } // no lock to confirm (checked earlier, so rare)
            startActivityForResult(i, AUTH_REQ);
        } catch (Exception e) {
            authError = "the phone's unlock screen didn't open";
            authDone(false);
        }
    }

    private String authError = "";

    private void authDone(boolean ok) {
        Runnable r = ok ? afterAuth : authFailed;
        afterAuth = null;
        authFailed = null;
        if (r != null) r.run();
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == AUTH_REQ) authDone(result == RESULT_OK);
    }

    // ---------- one account after another ----------
    private void next() {
        ui.removeCallbacks(tick);
        idx++;
        if (idx >= items.size()) { done(); return; }
        JSONObject it = items.get(idx);
        key = it.optString("key");
        name = it.optString("name", "this account");
        kind = key.contains(":") ? key.substring(0, key.indexOf(':')) : "cash";
        acct = store.account(key);
        if (acct == null) { put(key, false, 0, "Auto update isn't on for this account.", false); next(); return; }
        String nowUrl = BankStore.httpsUrl(it.optString("url"));
        if (nowUrl == null || !acct.optString("host").equals(BankStore.siteOf(nowUrl))) {
            put(key, false, 0, "The account's site link changed. Turn auto update off and on again.", false);
            next();
            return;
        }
        forceTeach = forceTeachAll || it.optBoolean("teach", false) || acct.optJSONObject("anchor") == null;
        teachMode = false;
        paused = false;
        triedPage = false;
        userTries = 0;
        passTries = 0;
        lastSubmit = 0;
        lastLoginSeen = 0;
        title.setText(name + (items.size() > 1 ? "  (" + (idx + 1) + " of " + items.size() + ")" : ""));
        teachBtn.setText("Teach balance");
        trustBtn.setVisibility(View.GONE);

        String lid = acct.optString("lid", "");
        if (!creds.containsKey(lid)) { askLogin(); return; }
        open(acct.optString("url"));
    }

    private void open(String url) {
        status("Opening " + acct.optString("host") + "…");
        pageStart = System.currentTimeMillis();
        wv.stopLoading();
        wv.loadUrl(url);
        ui.removeCallbacks(tick);
        ui.postDelayed(tick, TICK_MS);
    }

    private String[] myCreds() { return creds.get(acct.optString("lid", "")); }

    // ---------- the login box ----------
    private void askLogin() { askLogin(""); }

    private void askLogin(String prefillUser) {
        final String site = acct.optString("host");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(8), pad, 0);
        final EditText user = new EditText(this);
        user.setHint("User name or online ID");
        user.setSingleLine(true);
        user.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        if (prefillUser != null && !prefillUser.isEmpty()) user.setText(prefillUser);
        final EditText pass = new EditText(this);
        pass.setHint("Password");
        pass.setSingleLine(true);
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (Build.VERSION.SDK_INT >= 26) { // lets your password manager fill these
            user.setAutofillHints(View.AUTOFILL_HINT_USERNAME);
            pass.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
        }
        CheckBox show = new CheckBox(this);
        show.setText("Show password");
        show.setOnCheckedChangeListener((b, on) -> {
            pass.setInputType(InputType.TYPE_CLASS_TEXT | (on ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            pass.setSelection(pass.getText().length());
        });
        box.addView(user);
        box.addView(pass);
        box.addView(show);
        final AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("Login for " + name)
                .setMessage("Saved only on this phone, encrypted and locked with your fingerprint or screen lock. Ledger only types it on " + site + ".")
                .setView(box)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", (x, w) -> { put(key, false, 0, "No login saved.", false); next(); })
                .setCancelable(false)
                .create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            final String u = user.getText().toString().trim(), p = pass.getText().toString();
            if (u.isEmpty() || p.isEmpty()) { toast("Enter both your user name and password."); return; }
            d.dismiss();
            saveLogin(site, u, p, false);
        }));
        d.show();
    }

    private void saveLogin(String site, String u, String p, boolean retried) {
        try {
            BankStore.ensureKey(); // make the lock key before unlocking, so the unlock counts for it
        } catch (Exception e) {
            saveFailed(site, u, "Ledger couldn't make its lock key on this phone (" + why(e) + ").");
            return;
        }
        Runnable doSave = () -> {
            try {
                String lid = store.saveLogin(site, u, p);
                JSONObject a = store.account(key);
                if (a == null) a = acct;
                a.put("lid", lid);
                store.putAccount(key, a);
                acct = a;
                creds.put(lid, new String[]{u, p});
                open(acct.optString("url"));
            } catch (UserNotAuthenticatedException e) {
                if (!retried) saveLogin(site, u, p, true);
                else saveFailed(site, u, "The unlock didn't reach the login lock.");
            } catch (Exception e) {
                saveFailed(site, u, "Ledger couldn't save the login (" + why(e) + ").");
            }
        };
        authenticate("Lock your " + site + " login", doSave, () -> saveFailed(site, u,
                authError.isEmpty() ? "Unlock cancelled." : "Unlock didn't finish: " + authError + "."));
    }

    /** Keeps the bank screen open and offers another try instead of closing. Never shows the password. */
    private void saveFailed(String site, String u, String reason) {
        if (finished) return;
        new AlertDialog.Builder(this)
                .setTitle("Login not saved yet")
                .setMessage(reason)
                .setPositiveButton("Try again", (d, w) -> askLogin(u))
                .setNegativeButton("Cancel", (d, w) -> { put(key, false, 0, "No login saved. " + reason, false); next(); })
                .setCancelable(false)
                .show();
    }

    private static String why(Exception e) {
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : ": " + (m.length() > 120 ? m.substring(0, 120) : m));
    }

    // ---------- every 1.2 s: look at the page and act ----------
    private void tick() {
        if (finished || paused || acct == null) return;
        try {
            JSONObject cfg = new JSONObject().put("hosts", BankStore.hostsOf(acct));
            JSONObject anchor = acct.optJSONObject("anchor");
            if (anchor != null) cfg.put("anchor", anchor);
            wv.evaluateJavascript(script + ";window.__ledgerBank.scan(" + cfg + ")", this::onScan);
        } catch (Exception e) {
            ui.postDelayed(tick, TICK_MS);
        }
    }

    private void onScan(String raw) {
        if (finished || paused) return;
        ui.postDelayed(tick, TICK_MS);
        JSONObject r;
        try {
            Object v = new JSONTokener(raw).nextValue();
            if (!(v instanceof String)) return; // page still loading
            r = new JSONObject((String) v);
        } catch (Exception e) { return; }
        long now = System.currentTimeMillis();
        lastHost = r.optString("host");
        boolean allowed = r.optBoolean("hostOk");

        JSONObject taught = r.optJSONObject("taught");
        if (taught != null) { onTaught(taught, r.optString("url")); return; }

        boolean login = r.optBoolean("pw") || (r.optBoolean("user") && r.optInt("count") == 0);
        if (login) {
            lastLoginSeen = now;
            if (!allowed) {
                status(r.optBoolean("https") ? "This sign-in page is on " + lastHost + ", not " + acct.optString("host")
                        + ". Sign in yourself, or tap Trust if this really is your bank's sign-in page."
                        : "This page isn't secure (no https), so Ledger won't type your login here.");
                trustBtn.setVisibility(r.optBoolean("https") ? View.VISIBLE : View.GONE);
                return;
            }
            trustBtn.setVisibility(View.GONE);
            String[] c = myCreds();
            if (c == null || now - lastSubmit < SUBMIT_GAP_MS) return;
            if (r.optBoolean("pw")) {
                if (passTries >= 2) { status("The sign-in didn't go through. Check the page and sign in yourself, or tap Skip."); return; }
                passTries++;
                fill(r.optBoolean("user") ? c[0] : null, c[1]);
                status("Signing in…");
            } else {
                if (userTries >= 2) { status("Ledger couldn't get past this page. Sign in yourself, or tap Skip."); return; }
                userTries++;
                fill(c[0], null);
                status("Entering your user name…");
            }
            lastSubmit = now;
            return;
        }
        trustBtn.setVisibility(View.GONE);
        int count = r.optInt("count");
        JSONObject found = r.optJSONObject("found");

        if (forceTeach) {
            if (count > 0 && !teachMode && now - lastLoginSeen > 1500) setTeach(true);
            if (teachMode) status("Tap " + name + "'s balance on the page. Ledger outlined the amounts it can read in green. Turn Teach off to move around the site.");
            else if (count == 0) status("Sign in if the site asks (codes and security questions too), then go to the page that shows the balance.");
            else status("Go to the page that shows " + name + "'s balance, then tap Teach balance.");
            return;
        }
        if (found != null && !teachMode) { success(found.optDouble("v"), false); return; }
        if (teachMode) { status("Tap " + name + "'s balance on the page."); return; }

        long since = now - Math.max(lastLoginSeen, pageStart);
        String pageUrl = acct.optString("pageUrl", "");
        if (count > 0 && since > 8000 && !triedPage && !pageUrl.isEmpty() && !sameUrl(r.optString("url"), pageUrl)) {
            triedPage = true;
            pageStart = now;
            status("Opening the page where the balance was last time…");
            wv.loadUrl(pageUrl);
        } else if (count > 0 && since > 25000) {
            status("Couldn't find " + name + "'s balance here" + (r.optBoolean("ambiguous") ? " (more than one amount looks like it)" : "")
                    + ". Go to the page that shows it and tap Teach balance, or tap Skip.");
        } else if (count == 0) {
            status("Waiting for the site… finish any security check it shows.");
        } else {
            status("Looking for the balance…");
        }
    }

    private static boolean sameUrl(String a, String b) {
        return strip(a).equals(strip(b));
    }
    private static String strip(String u) {
        int q = u.indexOf('?');
        if (q >= 0) {
            int h = u.indexOf('#', q);
            u = u.substring(0, q) + (h >= 0 ? u.substring(h) : "");
        }
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    private void fill(String user, String pass) {
        try {
            JSONObject cfg = new JSONObject().put("hosts", BankStore.hostsOf(acct));
            if (user != null) cfg.put("u", user);
            if (pass != null) cfg.put("p", pass);
            // the page script itself refuses unless it's https on one of these hosts
            wv.evaluateJavascript(script + ";window.__ledgerBank.fill(" + cfg + ")", null);
        } catch (Exception ignored) {}
    }

    private void setTeach(boolean on) {
        teachMode = on;
        teachBtn.setText(on ? "Teach: on" : "Teach balance");
        wv.evaluateJavascript(script + ";window.__ledgerBank.teach(" + on + ")", null);
    }

    private void onTaught(JSONObject t, String url) {
        if (t.optBoolean("miss")) { status("That wasn't on an amount. Tap right on the balance."); return; }
        final double v = t.optDouble("v");
        final JSONObject anchor = t.optJSONObject("anchor");
        if (anchor == null) return;
        paused = true;
        new AlertDialog.Builder(this)
                .setTitle("Use " + money(v) + "?")
                .setMessage("Ledger will read this spot as " + name + "'s balance from now on.")
                .setPositiveButton("Use it", (d, w) -> {
                    try {
                        JSONObject a = store.account(key);
                        if (a == null) a = acct;
                        a.put("anchor", anchor).put("pageUrl", stripQuery(url));
                        store.putAccount(key, a);
                        acct = a;
                    } catch (Exception ignored) {}
                    setTeach(false);
                    paused = false;
                    success(v, true);
                })
                .setNegativeButton("Pick again", (d, w) -> { paused = false; ui.postDelayed(tick, TICK_MS); })
                .setCancelable(false)
                .show();
    }

    private static String stripQuery(String u) {
        if (u == null) return "";
        if (!u.startsWith("https://")) return "";
        int q = u.indexOf('?');
        if (q < 0) return u;
        int h = u.indexOf('#', q);
        return u.substring(0, q) + (h >= 0 ? u.substring(h) : "");
    }

    private void success(double v, boolean taught) {
        if (!"cash".equals(kind) && !"invest".equals(kind)) v = Math.abs(v); // cards and loans: amount owed
        v = Math.round(v * 100) / 100.0;
        put(key, true, v, "", taught);
        status("Got it: " + money(v));
        ui.removeCallbacks(tick);
        ui.postDelayed(this::next, 700);
    }

    private void put(String k, boolean ok, double amount, String msg, boolean taught) {
        try {
            results.put(new JSONObject().put("key", k).put("ok", ok).put("amount", amount).put("msg", msg).put("taught", taught));
            JSONObject a = store.account(k);
            if (a != null) {
                a.put("lastAt", System.currentTimeMillis()).put("lastOk", ok).put("lastMsg", ok ? "" : msg);
                store.putAccount(k, a);
            }
        } catch (Exception ignored) {}
    }

    private void failAll(String msg) {
        for (int i = Math.max(idx, 0); i < items.size(); i++) {
            String k = items.get(i).optString("key");
            boolean seen = false;
            for (int j = 0; j < results.length(); j++) if (k.equals(results.optJSONObject(j).optString("key"))) seen = true;
            if (!seen) put(k, false, 0, msg, false);
        }
    }

    private void done() {
        if (finished) return;
        finished = true;
        ui.removeCallbacksAndMessages(null);
        creds.clear();
        try {
            Intent out = new Intent().putExtra(RESULT, new JSONObject().put("mode", mode).put("results", results).toString());
            setResult(RESULT_OK, out);
        } catch (Exception e) {
            setResult(RESULT_CANCELED);
        }
        if (wv != null) {
            CookieManager.getInstance().flush();
            wv.stopLoading();
            wv.loadUrl("about:blank");
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        creds.clear();
        if (wv != null) { wv.destroy(); wv = null; }
        super.onDestroy();
    }

    private void back() {
        if (wv != null && wv.canGoBack()) { wv.goBack(); return; }
        stopHere();
    }

    private void stopHere() {
        failAll("Stopped");
        done();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { back(); }

    // ---------- screen ----------
    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0C0F14);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setPadding(dp(14), dp(10), dp(14), dp(8));
        bar.setBackgroundColor(0xFF151A22);
        title = new TextView(this);
        title.setTextColor(0xFFE8ECF2);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        status = new TextView(this);
        status.setTextColor(0xFFA9B3C1);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setPadding(0, dp(4), 0, dp(6));
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        teachBtn = button("Teach balance", v -> { if (acct != null) { setTeach(!teachMode); if (teachMode) forceTeach = true; } });
        trustBtn = button("Trust this page", v -> trustHere());
        trustBtn.setVisibility(View.GONE);
        skipBtn = button("Skip", v -> { if (acct != null && !finished) { put(key, false, 0, "Skipped", false); next(); } });
        Button close = button("Done", v -> stopHere());
        btns.addView(teachBtn);
        btns.addView(trustBtn);
        btns.addView(skipBtn);
        btns.addView(close);
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.addView(btns);
        bar.addView(title);
        bar.addView(status);
        bar.addView(hs);
        root.addView(bar);

        wv = new WebView(this);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSupportMultipleWindows(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSaveFormData(false);
        // some banks turn away anything that says it's an in-app WebView
        s.setUserAgentString(s.getUserAgentString().replace("; wv", ""));
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                String sch = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
                return !(sch.equals("https") || sch.equals("http")); // no app links, intents or downloads
            }
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                pageStart = System.currentTimeMillis();
            }
        });
        root.addView(wv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(root);
        title.setText("Auto update");
        status("Getting ready…");

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
    }

    private void trustHere() {
        final String host = lastHost == null ? "" : lastHost.toLowerCase(Locale.US);
        if (host.isEmpty() || acct == null) return;
        paused = true;
        new AlertDialog.Builder(this)
                .setTitle("Type your login on " + host + "?")
                .setMessage("Only say yes if this is really " + acct.optString("host")
                        + "'s sign-in page (check the address bar in your browser if unsure). Ledger will fill your login here from now on.")
                .setPositiveButton("Trust it", (d, w) -> {
                    try {
                        JSONObject a = store.account(key);
                        if (a == null) a = acct;
                        JSONArray hs = a.optJSONArray("hosts");
                        if (hs == null) hs = new JSONArray();
                        hs.put(host.startsWith("www.") ? host.substring(4) : host);
                        a.put("hosts", hs);
                        store.putAccount(key, a);
                        acct = a;
                    } catch (Exception ignored) {}
                    trustBtn.setVisibility(View.GONE);
                    paused = false;
                    ui.postDelayed(tick, 200);
                })
                .setNegativeButton("No", (d, w) -> { paused = false; ui.postDelayed(tick, TICK_MS); })
                .show();
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(dp(6));
        b.setLayoutParams(lp);
        return b;
    }

    private void status(String s) { if (status != null) status.setText(s); }

    private void toast(String s) { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show(); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private static String money(double v) { return NumberFormat.getCurrencyInstance(Locale.US).format(v); }

    private String readAsset(String path) {
        try (InputStream in = getAssets().open(path)) {
            byte[] buf = new byte[in.available()];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
