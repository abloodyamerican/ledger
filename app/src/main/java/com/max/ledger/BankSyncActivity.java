package com.max.ledger;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.provider.Telephony;
import android.security.keystore.UserNotAuthenticatedException;
import android.telephony.SmsMessage;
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
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import androidx.core.content.ContextCompat;

import com.google.android.gms.auth.api.phone.SmsRetriever;
import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.common.api.Status;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The "Auto update" screen: opens each account's site, signs in with the saved login, and
 * reads the balance from the page. The first time (or when you ask to re-teach), you tap the
 * balance once so Ledger learns where it sits.
 *
 * Runs in its own process (":bank") with its own WebView data folder, so bank cookies stay
 * apart from Ledger's page and out of backups. The bank page gets no bridge into Ledger;
 * this screen only reads what bankpage.js reports. Screenshots of it are blocked.
 *
 * Intent: mode = setup | run | forget | settings, items = [{key,url,name,last4}], teach = re-learn the balance.
 *
 * Texted passcodes: "One tap" uses Android's SMS User Consent (you tap Allow on each text);
 * "Hands-free" uses the SMS permission but only reads texts from the bank's number. Either way
 * only the code digits are kept, in memory, just long enough to type them on the bank's page.
 * Result: "result" = {mode, results:[{key, ok, amount, msg, taught}]}.
 */
public class BankSyncActivity extends Activity {

    static final String MODE = "mode", ITEMS = "items", TEACH = "teach", RESULT = "result";
    private static final int AUTH_REQ = 70, SMS_REQ = 71, PERM_REQ = 72;
    private static final Pattern CODE = Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)");
    private static final long TICK_MS = 1200, SUBMIT_GAP_MS = 4500;
    private static boolean dataDirSet = false;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private BankStore store;
    private String mode;
    private final List<JSONObject> items = new ArrayList<>();
    private boolean forceTeachAll;
    private final JSONArray results = new JSONArray();
    private final Map<String, String[]> creds = new HashMap<>(); // login id -> {user, pass}; memory only
    private final Map<String, Map<String, String>> answers = new HashMap<>(); // login id -> {question hash -> answer}; memory only
    private Runnable afterAuth, authFailed;

    // views
    private WebView wv;
    private TextView title, status;
    private Button teachBtn, trustBtn, skipBtn, codesBtn;

    // the account being worked on
    private int idx = -1;
    private String key, name, kind;
    private JSONObject acct;
    private boolean teachMode, forceTeach, paused, finished, triedPage;
    private int userTries, passTries;
    private long lastSubmit, lastLoginSeen, pageStart;
    private String lastHost = "";
    private String last4 = "";            // the account's last 4 digits, to pick its row on a page with several
    private String prevOkHost = "";       // site the last account was read from (still signed in there)
    private boolean stayedOnPage, summaryShown;
    private int signinClicks;
    private long lastClick;
    private String script;
    private final Runnable tick = this::tick;

    // texted passcode
    private BroadcastReceiver smsRx;
    private String smsListening = "";     // "", "tap" or "auto"
    private int otpSends;
    private long lastOtpAt, codeFilledAt;
    private Runnable permYes, permNo;

    // security questions (this account)
    private final Set<String> sqFilled = new HashSet<>(), sqAsked = new HashSet<>();
    private long sqFilledAt;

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
        else if ("settings".equals(mode)) showSettings();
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
        final boolean byDigits = !l4(it).isEmpty();
        forceTeachAll = !byDigits;
        final JSONObject acctF = a;
        String other = store.loginForHost(site);
        if (other != null && !other.equals(a.optString("lid"))) {
            new AlertDialog.Builder(this)
                    .setTitle("Use your saved " + site + " login?")
                    .setMessage("Another account already has a login saved for " + site + ".")
                    .setPositiveButton("Use it", (d, w) -> {
                        try { acctF.put("lid", other); } catch (Exception ignored) {}
                        store.putAccount(k, acctF);
                        if (byDigits) { // read it with the other accounts next time: no extra sign-in and passcode now
                            info(k, "Auto update is on. Ledger reads it by ••" + l4(it) + " with your other " + site + " accounts on the next update.");
                            done();
                        } else unlockThenStart();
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
                    JSONArray qa = store.readQuestions(lid);
                    Map<String, String> m = new HashMap<>();
                    for (int i = 0; i < qa.length(); i++) m.put(qa.getJSONObject(i).optString("h"), qa.getJSONObject(i).optString("a"));
                    answers.put(lid, m);
                }
            } catch (UserNotAuthenticatedException e) {
                failAll("Ledger couldn't unlock your saved logins. Try again.");
                done();
                return;
            } catch (Exception e) {
                // the phone's lock-screen key was reset: the saved logins can't be read any more
                store.dropAllLogins();
                creds.clear();
                answers.clear();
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
        else if (req == SMS_REQ) {
            smsListening = ""; // listen again on the next check, in case the site sends another code
            if (result == RESULT_OK && data != null) {
                String code = codeIn(data.getStringExtra(SmsRetriever.EXTRA_SMS_MESSAGE));
                if (code != null) fillCode(code);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != PERM_REQ) return;
        Runnable r = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED ? permYes : permNo;
        permYes = null;
        permNo = null;
        if (r != null) r.run();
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
        last4 = l4(it);
        forceTeach = forceTeachAll || it.optBoolean("teach", false) || (acct.optJSONObject("anchor") == null && last4.isEmpty());
        signinClicks = 0;
        lastClick = 0;
        stayedOnPage = false;
        stopSms();
        otpSends = 0;
        lastOtpAt = 0;
        codeFilledAt = 0;
        sqFilled.clear();
        sqAsked.clear();
        sqFilledAt = 0;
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
        codesBtn.setVisibility(View.VISIBLE);

        String lid = acct.optString("lid", "");
        if (!creds.containsKey(lid)) { askLogin(); return; }
        String here = wv.getUrl();
        if (!forceTeach && !prevOkHost.isEmpty() && prevOkHost.equals(acct.optString("host")) && here != null && here.startsWith("https://")) {
            // still signed in from the account before: read this one off the same page, no second sign-in
            stayedOnPage = true;
            pageStart = System.currentTimeMillis();
            status("Looking for " + name + (last4.isEmpty() ? "" : " (••" + last4 + ")") + " on this page…");
            ui.removeCallbacks(tick);
            ui.postDelayed(tick, TICK_MS);
            return;
        }
        open(acct.optString("url"));
    }

    private static String l4(JSONObject it) {
        String d = it.optString("last4", "").replaceAll("\\D", "");
        return d.length() == 4 ? d : "";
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
        user.setHint("User name, email or phone number");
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
        final CheckBox codeOnly = new CheckBox(this);
        codeOnly.setText("No password: this site texts or emails me a code");
        codeOnly.setOnCheckedChangeListener((b, on) -> {
            pass.setVisibility(on ? View.GONE : View.VISIBLE);
            show.setVisibility(on ? View.GONE : View.VISIBLE);
        });
        box.addView(user);
        box.addView(codeOnly);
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
            final String u = user.getText().toString().trim(), p = codeOnly.isChecked() ? "" : pass.getText().toString();
            if (u.isEmpty()) { toast("Enter your user name, email or phone number."); return; }
            if (p.isEmpty() && !codeOnly.isChecked()) { toast("Enter your password, or tick No password."); return; }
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
            if (!last4.isEmpty()) cfg.put("last4", last4);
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

        JSONObject sq = r.optJSONObject("sq");
        if (sq != null && !sq.optString("q").isEmpty()) { onQuestion(sq.optString("q"), allowed, now); return; }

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
            if (r.optBoolean("pw") && c[1].isEmpty()) {
                status("This page asks for a password, but this login is saved as code-only. Sign in yourself, or tap Skip.");
                return;
            }
            if (r.optBoolean("pw")) {
                if (passTries >= 2) { status("The sign-in didn't go through. Check the page and sign in yourself, or tap Skip."); return; }
                passTries++;
                fill(r.optBoolean("user") ? c[0] : null, c[1]);
                status("Signing in…");
            } else {
                if (userTries >= 2) { status("Ledger couldn't get past this page. Sign in yourself, or tap Skip."); return; }
                userTries++;
                fill(c[0], null);
                status(c[1].isEmpty() ? "Entering your phone number or email…" : "Entering your user name…");
            }
            lastSubmit = now;
            return;
        }
        trustBtn.setVisibility(View.GONE);
        int count = r.optInt("count");
        JSONObject found = r.optJSONObject("found");
        boolean l4seen = r.optBoolean("l4seen");
        String signin = r.optString("signin", "");
        String site = acct.optString("host");

        if (found != null && !teachMode && !forceTeach) { onFound(found, r.optString("url")); return; }

        // one-time passcode: have it texted, then type it (by text-code setting, or the person does)
        if (r.optBoolean("otp")) {
            lastLoginSeen = now;
            lastOtpAt = now;
            if (teachMode) setTeach(false);
            onOtp(r, allowed, now);
            return;
        }
        if (!smsListening.isEmpty() && now - lastOtpAt > 90000) stopSms();

        // not signed in yet and no login boxes: press the site's own Sign in button
        if (!signin.isEmpty() && allowed && lastSubmit == 0 && !l4seen && signinClicks < 3
                && now - lastClick > 3500 && now - pageStart > 1500) {
            signinClicks++;
            lastClick = now;
            clickSignin();
            status("Opening " + site + "'s sign-in page…");
            return;
        }

        if (forceTeach) {
            boolean signedIn = l4seen || signin.isEmpty() || signinClicks >= 3 || (lastSubmit > 0 && now - lastSubmit > 4000);
            if (count > 0 && !teachMode && signedIn && now - lastLoginSeen > 1500) setTeach(true);
            if (teachMode) status("Tap " + name + "'s balance on the page. Ledger outlined the amounts it can read in green. Turn Teach off to move around the site.");
            else if (count == 0) status("Sign in if the site asks (passcodes and security questions too), then go to the page that shows the balance.");
            else status("Go to the page that shows " + name + "'s balance, then tap Teach balance.");
            return;
        }
        if (teachMode) { status("Tap " + name + "'s balance on the page."); return; }

        long since = now - Math.max(lastLoginSeen, pageStart);
        String pageUrl = acct.optString("pageUrl", "");
        String which = last4.isEmpty() ? name + "'s balance" : name + " (••" + last4 + ")";
        if (count > 0 && since > 8000 && !triedPage && !pageUrl.isEmpty() && !sameUrl(r.optString("url"), pageUrl)) {
            triedPage = true;
            pageStart = now;
            status("Opening the page where the balance was last time…");
            wv.loadUrl(pageUrl);
        } else if (stayedOnPage && since > 10000 && !l4seen) {
            stayedOnPage = false;
            open(acct.optString("url"));
        } else if (l4seen && since > 6000) {
            status("Found ••" + last4 + " but not a balance next to it. Tap Teach balance and tap it, or tap Skip.");
        } else if (count > 0 && since > 25000) {
            status("Couldn't find " + which + " here" + (r.optBoolean("ambiguous") ? " (more than one amount looks like it)" : "")
                    + ". Go to the page that shows it and tap Teach balance, or tap Skip.");
        } else if (count == 0) {
            status("Waiting for the site… finish any security check it shows.");
        } else {
            status("Looking for " + which + "…");
        }
    }

    // ---------- texted passcode ----------
    private void onOtp(JSONObject r, boolean allowed, long now) {
        String site = acct.optString("host");
        JSONObject st = store.site(site);
        String codes = st.optString("codes", "tap"), sender = st.optString("sender", "");
        if (codes.equals("auto") && !hasSmsPermission()) codes = "tap";
        if (!allowed) {
            status("This passcode page is on " + lastHost + ", not " + site + ". Ledger won't type a code here; finish it yourself if it's really your bank.");
            return;
        }
        if (!codes.equals("off")) startSms(codes, sender);
        if (!codes.equals("off") && !r.optBoolean("otpField") && otpSends < 1 && now - pageStart > 1500) {
            otpSends++;
            js("otpSend", hostsCfg());
            status("Asking " + site + " to text the passcode…");
            return;
        }
        if (codeFilledAt > 0) {
            status(now - codeFilledAt < 12000 ? "Passcode entered. Waiting for " + site + "…"
                    : "If the passcode didn't work, have " + site + " send a new one; Ledger types it when it comes. Or type it on the page.");
            return;
        }
        if (codes.equals("tap")) status("When " + site + "'s text comes, tap Allow and Ledger types the passcode. (Or type it on the page.)");
        else if (codes.equals("auto")) status("Waiting for " + site + "'s text" + (sender.isEmpty() ? "" : " from " + sender) + ". Ledger types the passcode when it comes.");
        else status("Finish the passcode step on the page: have " + site + " send the code, type it in, then tap Verify. Ledger carries on after that.");
    }

    private boolean hasSmsPermission() {
        return checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED;
    }

    private void startSms(String mode, String sender) {
        if (mode.equals(smsListening)) return;
        stopSms();
        try {
            if (mode.equals("tap")) {
                // Android shows the text and asks first; only that one text comes back, only if you tap Allow
                SmsRetriever.getClient(this).startSmsUserConsent(sender.isEmpty() ? null : sender);
                smsRx = new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) {
                        if (!SmsRetriever.SMS_RETRIEVED_ACTION.equals(i.getAction()) || i.getExtras() == null) return;
                        Status st = parcel(i.getExtras(), SmsRetriever.EXTRA_STATUS, Status.class);
                        if (st == null || st.getStatusCode() != CommonStatusCodes.SUCCESS) return;
                        Intent consent = parcel(i.getExtras(), SmsRetriever.EXTRA_CONSENT_INTENT, Intent.class);
                        if (consent == null) return;
                        ComponentName cn = consent.resolveActivity(getPackageManager());
                        int f = consent.getFlags();
                        if (cn == null || !"com.google.android.gms".equals(cn.getPackageName())
                                || (f & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) != 0) return;
                        try { startActivityForResult(consent, SMS_REQ); } catch (Exception ignored) {}
                    }
                };
                ContextCompat.registerReceiver(this, smsRx, new IntentFilter(SmsRetriever.SMS_RETRIEVED_ACTION),
                        SmsRetriever.SEND_PERMISSION, null, ContextCompat.RECEIVER_EXPORTED);
            } else {
                // hands-free: Android delivers every incoming text; anything not from the bank's number is ignored
                smsRx = new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) {
                        if (!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(i.getAction())) return;
                        SmsMessage[] ms = Telephony.Sms.Intents.getMessagesFromIntent(i);
                        if (ms == null || ms.length == 0 || ms[0] == null) return;
                        String from = ms[0].getOriginatingAddress();
                        StringBuilder b = new StringBuilder();
                        for (SmsMessage m : ms) if (m != null && m.getMessageBody() != null) b.append(m.getMessageBody());
                        onText(from, b.toString());
                    }
                };
                ContextCompat.registerReceiver(this, smsRx, new IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION),
                        Manifest.permission.BROADCAST_SMS, null, ContextCompat.RECEIVER_EXPORTED);
            }
            smsListening = mode;
        } catch (Exception e) {
            smsRx = null;
            smsListening = "failed"; // don't retry every second; the person types the code
        }
    }

    private void stopSms() {
        if (smsRx != null) { try { unregisterReceiver(smsRx); } catch (Exception ignored) {} }
        smsRx = null;
        smsListening = "";
    }

    @SuppressWarnings("deprecation")
    private static <T extends android.os.Parcelable> T parcel(Bundle b, String k, Class<T> cls) {
        try {
            if (Build.VERSION.SDK_INT >= 33) return b.getParcelable(k, cls);
            Object o = b.getParcelable(k);
            return cls.isInstance(o) ? cls.cast(o) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Hands-free: a text arrived. Only the bank's number counts; the text itself is dropped right away. */
    private void onText(String from, String body) {
        if (acct == null || finished || !"auto".equals(smsListening)) return;
        if (System.currentTimeMillis() - lastOtpAt > 5 * 60_000) return;
        String code = codeIn(body);
        if (code == null || from == null) return;
        final String host = acct.optString("host");
        String sender = store.site(host).optString("sender", "");
        if (!sender.isEmpty()) {
            if (sameSender(from, sender)) fillCode(code);
            return;
        }
        // no number set yet: learn it from this text, if you say it's the bank's
        final String num = from.replaceAll("[^0-9+]", "");
        if (num.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("Is " + num + " " + host + "?")
                .setMessage("A passcode text just came from " + num + ". If it's from " + host
                        + ", Ledger types this code and from now on only reads texts from that number.")
                .setPositiveButton("Yes, use it", (d, w) -> { store.putSite(host, "auto", num); fillCode(code); })
                .setNegativeButton("No", null)
                .show();
    }

    static boolean sameSender(String a, String b) {
        String x = a.replaceAll("\\D", ""), y = b.replaceAll("\\D", "");
        if (x.isEmpty() || y.isEmpty()) return false;
        if (x.length() >= 10 && y.length() >= 10) return x.substring(x.length() - 10).equals(y.substring(y.length() - 10));
        return x.equals(y);
    }

    /** The code in a text: a 6-digit number if there is one, else the first 4 to 8 digits. */
    static String codeIn(String msg) {
        if (msg == null) return null;
        Matcher m = CODE.matcher(msg);
        String first = null;
        while (m.find()) {
            String d = m.group(1);
            if (d.length() == 6) return d;
            if (first == null) first = d;
        }
        return first;
    }

    private void fillCode(String code) {
        if (acct == null || finished || wv == null) return;
        try {
            JSONObject cfg = hostsCfg().put("code", code);
            wv.evaluateJavascript(script + ";window.__ledgerBank.otpFill(" + cfg + ")", v -> {
                boolean ok = false;
                try {
                    Object o = new JSONTokener(v).nextValue();
                    ok = o instanceof String && new JSONObject((String) o).optBoolean("filled");
                } catch (Exception ignored) {}
                if (ok) { codeFilledAt = System.currentTimeMillis(); status("Passcode entered. Waiting for " + acct.optString("host") + "…"); }
                else status("Got the passcode text but couldn't find where to type it. Type it on the page.");
            });
        } catch (Exception ignored) {}
    }

    private JSONObject hostsCfg() {
        JSONObject o = new JSONObject();
        try { o.put("hosts", BankStore.hostsOf(acct)); } catch (Exception ignored) {}
        return o;
    }

    private void js(String fn, JSONObject cfg) {
        if (wv != null) wv.evaluateJavascript(script + ";window.__ledgerBank." + fn + "(" + cfg + ")", null);
    }

    /** How this site's texted passcodes are handled. */
    private void codesDialog(final String host, final Runnable after) {
        JSONObject st = store.site(host);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        TextView intro = new TextView(this);
        intro.setText("When " + host + " texts you a passcode:");
        box.addView(intro);
        final RadioGroup g = new RadioGroup(this);
        final RadioButton tap = new RadioButton(this), auto = new RadioButton(this), off = new RadioButton(this);
        tap.setText("One tap: Android shows the text, you tap Allow, Ledger types the code");
        auto.setText("Hands-free: Ledger reads texts from the bank's number only and types the code");
        off.setText("Off: I'll type the code myself");
        tap.setId(View.generateViewId());
        auto.setId(View.generateViewId());
        off.setId(View.generateViewId());
        g.addView(tap);
        g.addView(auto);
        g.addView(off);
        String now = st.optString("codes", "tap");
        (now.equals("auto") ? auto : now.equals("off") ? off : tap).setChecked(true);
        box.addView(g);
        final TextView warn = new TextView(this);
        warn.setText("Hands-free needs Android's text-message permission, which covers all your texts. Ledger's code only reads texts from the number below and ignores the rest, but Ledger then holds both your password and the code. Some phones block this for apps installed from a file: then open App info for Ledger, tap ⋮, Allow restricted settings, and try again.");
        warn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        warn.setPadding(0, dp(6), 0, dp(6));
        warn.setVisibility(now.equals("auto") ? View.VISIBLE : View.GONE);
        box.addView(warn);
        final EditText num = new EditText(this);
        num.setInputType(InputType.TYPE_CLASS_PHONE);
        num.setHint("Bank's texting number (optional)");
        num.setText(st.optString("sender", ""));
        box.addView(num);
        final TextView numNote = new TextView(this);
        numNote.setText("Leave it blank and Ledger asks about the first code text it sees (hands-free) or shows any code text (one tap).");
        numNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        box.addView(numNote);
        g.setOnCheckedChangeListener((gr, id) -> warn.setVisibility(id == auto.getId() ? View.VISIBLE : View.GONE));
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new AlertDialog.Builder(this)
                .setTitle("Text passcodes")
                .setView(sv)
                .setPositiveButton("Save", (d, w) -> {
                    final String sender = num.getText().toString().replaceAll("[^0-9+]", "");
                    int id = g.getCheckedRadioButtonId();
                    final String pick = id == auto.getId() ? "auto" : id == off.getId() ? "off" : "tap";
                    stopSms();
                    if (pick.equals("auto") && !hasSmsPermission()) {
                        permYes = () -> { store.putSite(host, "auto", sender); toast("Hands-free passcodes are on for " + host + "."); after.run(); };
                        permNo = () -> {
                            store.putSite(host, "tap", sender);
                            new AlertDialog.Builder(this)
                                    .setTitle("Staying on One tap")
                                    .setMessage("Android didn't give Ledger the text-message permission. If it never asked, open App info for Ledger, tap ⋮ > Allow restricted settings, then pick Hands-free again.")
                                    .setPositiveButton("OK", (d2, w2) -> after.run())
                                    .setCancelable(false)
                                    .show();
                        };
                        requestPermissions(new String[]{Manifest.permission.RECEIVE_SMS}, PERM_REQ);
                        return;
                    }
                    store.putSite(host, pick, sender);
                    after.run();
                })
                .setNegativeButton("Cancel", (d, w) -> after.run())
                .setCancelable(false)
                .show();
    }

    // ---------- security questions ----------
    private void onQuestion(final String q, boolean allowed, long now) {
        lastLoginSeen = now;
        if (teachMode) setTeach(false);
        String site = acct.optString("host");
        if (!allowed) { status("This question is on " + lastHost + ", not " + site + ". Ledger won't answer it here; answer it yourself if it's really your bank."); return; }
        final String h = BankStore.qhash(q);
        final String lid = acct.optString("lid", "");
        Map<String, String> mine = answers.get(lid);
        String a = mine == null ? null : mine.get(h);
        if (a != null) {
            if (sqFilled.contains(h)) {
                if (now - sqFilledAt > 8000) status("The saved answer didn't get through. Answer the question on the page; you can fix the saved one in this account's auto update Settings.");
                return;
            }
            sqFilled.add(h);
            sqFilledAt = now;
            answerOnPage(a);
            status("Answering the security question…");
            return;
        }
        if (sqAsked.contains(h)) { status("Answer the security question on the page, then Ledger carries on."); return; }
        sqAsked.add(h);
        paused = true;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText ans = new EditText(this);
        ans.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ans.setHint("Your answer");
        box.addView(ans);
        final CheckBox keep = new CheckBox(this);
        keep.setText("Remember it (saved locked on this phone with your login)");
        keep.setChecked(true);
        box.addView(keep);
        new AlertDialog.Builder(this)
                .setTitle(site + " asks")
                .setMessage(q)
                .setView(box)
                .setPositiveButton("Answer", (d, w) -> {
                    String v = ans.getText().toString();
                    resume();
                    if (v.trim().isEmpty()) return;
                    sqFilled.add(h);
                    sqFilledAt = System.currentTimeMillis();
                    answerOnPage(v);
                    status("Answering the security question…");
                    if (keep.isChecked() && store.hasLogin(lid)) {
                        withKey("Save your security answer", () -> store.saveQuestion(lid, q, v), () -> {
                            Map<String, String> m = answers.get(lid);
                            if (m == null) { m = new HashMap<>(); answers.put(lid, m); }
                            m.put(h, v);
                            toast("Saved. Ledger answers that question from now on.");
                        }, () -> {});
                    }
                })
                .setNegativeButton("I'll answer on the page", (d, w) -> resume())
                .setCancelable(false)
                .show();
    }

    private void answerOnPage(String a) {
        try { js("answer", hostsCfg().put("a", a)); } catch (Exception ignored) {}
    }

    private void resume() {
        paused = false;
        ui.removeCallbacks(tick);
        ui.postDelayed(tick, 300);
    }

    private interface KeyOp { void run() throws Exception; }

    /** Runs something that needs the lock key, asking you to unlock first if it's been more than 30 s. */
    private void withKey(String reason, KeyOp op, Runnable ok, Runnable fail) {
        try {
            op.run();
            ok.run();
        } catch (UserNotAuthenticatedException e) {
            authenticate(reason, () -> {
                try { op.run(); ok.run(); }
                catch (Exception e2) { toast("Not saved: " + why(e2)); fail.run(); }
            }, () -> { toast("Not saved."); fail.run(); });
        } catch (Exception e) {
            toast("Not saved: " + why(e));
            fail.run();
        }
    }

    // ---------- account settings (from Ledger's auto update section) ----------
    private void showSettings() {
        JSONObject it = items.get(0);
        final String k = it.optString("key"), nm = it.optString("name", "this account");
        final JSONObject a = store.account(k);
        if (a == null) { done(); return; }
        title.setText(nm);
        status("Auto update settings");
        final String host = a.optString("host"), lid = a.optString("lid", "");
        String codes = store.site(host).optString("codes", "tap");
        String[] rows = {
                "Text passcodes: " + (codes.equals("auto") ? "Hands-free" : codes.equals("off") ? "Off" : "One tap"),
                "Security questions: " + store.questionCount(lid) + " saved"
        };
        new AlertDialog.Builder(this)
                .setTitle(nm + " auto update")
                .setItems(rows, (d, w) -> {
                    if (w == 0) codesDialog(host, this::showSettings);
                    else if (!store.hasLogin(lid)) { toast("No saved login for " + host + " yet. Run an update first."); showSettings(); }
                    else authenticate("Show your saved security answers", () -> {
                        try { questionsList(lid, host, store.readQuestions(lid)); }
                        catch (Exception e) { toast("Couldn't unlock them: " + why(e)); showSettings(); }
                    }, this::showSettings);
                })
                .setNegativeButton("Close", (d, w) -> done())
                .setCancelable(false)
                .show();
    }

    private void questionsList(final String lid, final String host, final JSONArray qa) {
        String[] rows = new String[qa.length() + 1];
        for (int i = 0; i < qa.length(); i++) rows[i] = qa.optJSONObject(i).optString("q");
        rows[qa.length()] = "+ Add a question";
        new AlertDialog.Builder(this)
                .setTitle(host + " security questions")
                .setItems(rows, (d, w) -> editQuestion(lid, host, qa, w < qa.length() ? w : -1))
                .setNegativeButton("Back", (d, w) -> showSettings())
                .setCancelable(false)
                .show();
    }

    private void editQuestion(final String lid, final String host, final JSONArray qa, final int i) {
        final JSONObject cur = i >= 0 ? qa.optJSONObject(i) : null;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText q = new EditText(this), a = new EditText(this);
        q.setHint("Question, as the site shows it");
        q.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        a.setHint("Answer");
        a.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        if (cur != null) { q.setText(cur.optString("q")); a.setText(cur.optString("a")); }
        box.addView(q);
        box.addView(a);
        final Runnable back = () -> questionsList(lid, host, qa);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(cur == null ? "Add a question" : "Edit question")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    final String qs = q.getText().toString().trim(), as = a.getText().toString();
                    if (BankStore.norm(qs).isEmpty() || as.trim().isEmpty()) { toast("Fill in both the question and the answer."); back.run(); return; }
                    final String oldH = cur == null ? null : cur.optString("h");
                    final String newH = BankStore.qhash(qs);
                    withKey("Save your security answer", () -> {
                        if (oldH != null && !oldH.equals(newH)) store.deleteQuestion(lid, oldH);
                        store.saveQuestion(lid, qs, as);
                    }, () -> {
                        JSONArray keep = new JSONArray();
                        for (int j = 0; j < qa.length(); j++) {
                            String h = qa.optJSONObject(j).optString("h");
                            if (!h.equals(oldH) && !h.equals(newH)) keep.put(qa.optJSONObject(j));
                        }
                        try { keep.put(new JSONObject().put("h", newH).put("q", qs).put("a", as)); } catch (Exception ignored) {}
                        questionsList(lid, host, keep);
                    }, back);
                })
                .setNegativeButton("Cancel", (d, w) -> back.run())
                .setCancelable(false);
        if (cur != null) b.setNeutralButton("Delete", (d, w) -> {
            store.deleteQuestion(lid, cur.optString("h"));
            JSONArray keep = new JSONArray();
            for (int j = 0; j < qa.length(); j++) if (j != i) keep.put(qa.optJSONObject(j));
            questionsList(lid, host, keep);
        });
        b.show();
    }

    /** A balance found on its own (by the last 4 digits or the learned spot). The first time, check with you. */
    private void onFound(JSONObject f, String url) {
        final double v = f.optDouble("v");
        boolean known = acct.optJSONObject("anchor") != null || acct.optBoolean("l4ok");
        if (known) { confirmFound(v); return; }
        final JSONObject anchor = f.optJSONObject("anchor");
        paused = true;
        ui.removeCallbacks(tick);
        new AlertDialog.Builder(this)
                .setTitle("Use " + money(v) + " for " + name + "?")
                .setMessage("Ledger found this next to ••" + last4 + " on the page. If it's right, Ledger reads it there from now on.")
                .setPositiveButton("Use it", (d, w) -> {
                    try {
                        JSONObject a = store.account(key);
                        if (a == null) a = acct;
                        a.put("l4ok", true);
                        if (anchor != null) a.put("anchor", anchor).put("pageUrl", stripQuery(url));
                        store.putAccount(key, a);
                        acct = a;
                    } catch (Exception ignored) {}
                    paused = false;
                    success(v, true);
                })
                .setNegativeButton("No, I'll tap it", (d, w) -> tapInstead())
                .setNeutralButton("Skip", (d, w) -> skipThis())
                .setCancelable(false)
                .show();
    }

    /** Read from the saved spot. Nothing is saved until you say it's right, and the next account waits. */
    private void confirmFound(final double v) {
        paused = true;
        ui.removeCallbacks(tick);
        if (teachMode) setTeach(false);
        String shown = money(("cash".equals(kind) || "invest".equals(kind)) ? v : Math.abs(v));
        String[] rows = {
                "✓  Use " + shown,
                "✗  Wrong: I'll tap the right one",
                "↻  Wrong: wait and read again",
                "Skip " + name
        };
        status("Found " + shown + ". Is that right?");
        new AlertDialog.Builder(this)
                .setTitle(name + ": " + shown + "?")
                .setItems(rows, (d, w) -> {
                    if (w == 0) { paused = false; success(v, false); }
                    else if (w == 1) tapInstead();
                    else if (w == 2) readAgain();
                    else skipThis();
                })
                .setCancelable(false)
                .show();
    }

    private void tapInstead() {
        paused = false;
        forceTeach = true;
        setTeach(true);
        status("Tap " + name + "'s balance on the page. Ledger reads that spot from now on.");
        ui.removeCallbacks(tick);
        ui.postDelayed(tick, TICK_MS);
    }

    /** The page may not have finished loading: give it a few seconds, then read once more. */
    private void readAgain() {
        paused = false;
        status("Waiting for the page to finish, then reading " + name + " again…");
        ui.removeCallbacks(tick);
        ui.postDelayed(tick, 4000);
    }

    private void skipThis() {
        paused = false;
        if (teachMode) setTeach(false);
        put(key, false, 0, "Skipped", false);
        prevOkHost = acct.optString("host"); // still signed in: the next account on this site reads the same page
        next();
    }

    private void clickSignin() {
        try {
            JSONObject cfg = new JSONObject().put("hosts", BankStore.hostsOf(acct));
            wv.evaluateJavascript(script + ";window.__ledgerBank.signin(" + cfg + ")", null);
        } catch (Exception ignored) {}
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
                .setNeutralButton("Skip", (d, w) -> skipThis())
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
        prevOkHost = acct.optString("host");
        status("Got it: " + money(v));
        ui.removeCallbacks(tick);
        ui.postDelayed(this::next, 700);
    }

    private void put(String k, boolean ok, double amount, String msg, boolean taught) {
        try {
            results.put(new JSONObject().put("key", k).put("ok", ok).put("amount", amount).put("msg", msg).put("taught", taught));
            if (!ok) prevOkHost = "";
            JSONObject a = store.account(k);
            if (a != null) {
                a.put("lastAt", System.currentTimeMillis()).put("lastOk", ok).put("lastMsg", ok ? "" : msg);
                store.putAccount(k, a);
            }
        } catch (Exception ignored) {}
    }

    private void info(String k, String msg) {
        try { results.put(new JSONObject().put("key", k).put("ok", false).put("info", msg)); } catch (Exception ignored) {}
    }

    private String nameOf(String k) {
        for (JSONObject it : items) if (k.equals(it.optString("key"))) return it.optString("name", "Account");
        return "Account";
    }

    /** What happened, account by account, shown before the screen closes. */
    private void showSummary() {
        int good = 0, bad = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            if (r == null) continue;
            String n = nameOf(r.optString("key"));
            if (sb.length() > 0) sb.append("\n\n");
            if (r.has("info")) { sb.append(n).append(": ").append(r.optString("info")); continue; }
            if (r.optBoolean("ok")) { good++; sb.append("✓ ").append(n).append(": ").append(money(r.optDouble("amount"))); }
            else {
                bad++;
                String m = r.optString("msg", "");
                sb.append("✗ ").append(n).append(": ").append("Stopped".equals(m) ? "stopped before the balance was read" : (m.isEmpty() ? "not updated" : m));
            }
        }
        String t = bad == 0 && good > 0 ? "Balance" + (good > 1 ? "s" : "") + " updated" : good == 0 ? (bad == 0 ? "Auto update" : "Not updated") : "Some updated";
        new AlertDialog.Builder(this)
                .setTitle(t)
                .setMessage(sb.toString())
                .setPositiveButton("OK", null)
                .setOnDismissListener(d -> done())
                .show();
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
        if (!summaryShown && !"forget".equals(mode) && results.length() > 0 && !isFinishing()) {
            summaryShown = true;
            paused = true;
            ui.removeCallbacks(tick);
            if (teachMode && wv != null) setTeach(false);
            try { showSummary(); return; } catch (Exception ignored) {}
        }
        finished = true;
        ui.removeCallbacksAndMessages(null);
        stopSms();
        creds.clear();
        answers.clear();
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
        stopSms();
        creds.clear();
        answers.clear();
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
        codesBtn = button("Text codes", v -> {
            if (acct == null || finished) return;
            final boolean was = paused;
            paused = true;
            codesDialog(acct.optString("host"), () -> { if (!was) resume(); });
        });
        codesBtn.setVisibility(View.GONE);
        Button close = button("Done", v -> stopHere());
        btns.addView(teachBtn);
        btns.addView(trustBtn);
        btns.addView(skipBtn);
        btns.addView(codesBtn);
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
