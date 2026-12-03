package com.max.ledger;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Auto update from an app: reads one dollar amount off the screen of an app that Ledger itself
 * just opened from an account's link, then brings Ledger back.
 *
 * Limits, on purpose:
 * - The service only receives the app being read: packageNames is set to that one app while a
 *   read is running and back to Ledger's own package the rest of the time.
 * - It reads only while a read is pending (started by a tap in Ledger), for at most 3 minutes.
 * - Nothing it sees is logged or written to disk. Only the amount goes back to the page, plus,
 *   kept on the phone, the buttons you tapped to reach the balance (their names, never
 *   anything with a digit or $ in it) so the next update can tap them for you.
 * - While reading, a small Ledger bubble shows "Read now" and "Stop".
 */
public class AppReadService extends AccessibilityService {

    static final class Cand {
        String amount, id = "", label = "";
        double value;
        int score, rank;
    }

    static final class Pending {
        String key = "", name = "", pkg = "", appLabel = "", pickId = "", pickLabel = "";
        String url = "";
        int pickRank = -1;
        boolean slow;         // a second try: wait longer for the app to load
        long at;
        // touched only on the service's main thread
        String lastSig;
        long sigAt, lastClickAt;
        boolean readNow, wasHidden, unreplayable;
        List<Cand> lastCands;
        final List<String[]> steps = new ArrayList<>(), replayed = new ArrayList<>(), recorded = new ArrayList<>();
        int stepIdx;

        /** The taps that reached the balance last time: [["view id","button text"],...] */
        void setSteps(String json) {
            steps.clear();
            try {
                JSONArray a = new JSONArray(json == null || json.isEmpty() ? "[]" : json);
                for (int i = 0; i < a.length() && i < MAX_STEPS; i++) {
                    JSONArray st = a.optJSONArray(i);
                    if (st != null) steps.add(new String[]{st.optString(0, ""), st.optString(1, "")});
                }
            } catch (Exception ignored) {}
        }

        boolean firstRead() { return pickId.isEmpty() && pickLabel.isEmpty() && pickRank < 0; }
    }

    static final class Result {
        String key = "", name = "", appLabel = "", amount = "", msg = "", url = "";
        boolean ok, confirm, slow;
        boolean stopped;      // you left before it was read: Update all stops too
        String steps;         // JSON path to the balance to keep, or null to forget it
        List<Cand> cands = new ArrayList<>();
    }

    // apps often draw a placeholder ($0.00, old numbers) before the real balance loads, so:
    // wait before the first look, need the same amounts for a while, and on a first read
    // keep watching a little longer for an amount labelled "balance"
    private static final long WAIT_MS = 2500, STEADY_MS = 1500, SETTLE_MS = 6000;
    private static final long TIMEOUT_MS = 180000, TICK_MS = 600;
    private static final int MAX_STEPS = 8;
    // never tap (or remember) anything that could move money or change the account
    private static final Pattern DANGER = Pattern.compile(
            "(?i)\\b(pay|send|transfer|buy|sell|confirm|submit|delete|remove|cancel|order|checkout|withdraw|deposit|"
            + "request|apply|sign ?out|log ?out|lock|close|invest|boost|borrow|cash ?out|add money|redeem|renew|upgrade|join)\\b");
    private static final int MAX_DEPTH = 40, MAX_NODES = 2500, MAX_CANDS = 6;
    private static final Pattern MONEY = Pattern.compile(
            "^\\(?[-−]?\\s*\\$\\s?((?:\\d{1,3}(?:,\\d{3})+)|\\d+)(\\.\\d{1,2})?\\)?$");
    private static final Pattern MONEY_IN = Pattern.compile(
            "[-−]?\\$\\s?((?:\\d{1,3}(?:,\\d{3})+)|\\d+)(\\.\\d{1,2})?");
    private static final Pattern HIDDEN = Pattern.compile("^\\$\\s?[•*·●]{2,}.*");

    private static AppReadService self;
    private static Pending pending;
    private static Result result;

    private final Handler h = new Handler(Looper.getMainLooper());
    private LinearLayout bubble;
    private TextView bubbleText;
    private WindowManager.LayoutParams bubbleLp;
    private final Runnable tick = this::tick;

    // ---------- called from Ledger ----------

    /** The service is connected and can read right now. */
    static boolean running() { return self != null; }

    /** Turned on in Accessibility settings (asks Android three ways; phones differ). */
    static boolean enabled(Context c) {
        if (self != null) return true;
        String pkg = c.getPackageName(), cls = AppReadService.class.getName();
        try {
            AccessibilityManager am = (AccessibilityManager) c.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                for (AccessibilityServiceInfo i : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                    ResolveInfo ri = i.getResolveInfo();
                    if (ri != null && ri.serviceInfo != null && pkg.equals(ri.serviceInfo.packageName)
                            && cls.equals(ri.serviceInfo.name)) return true;
                    String id = i.getId();
                    if (id != null && id.startsWith(pkg + "/") && id.endsWith("AppReadService")) return true;
                }
            }
        } catch (Exception ignored) {}
        try {
            String s = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (s != null) {
                ComponentName me = new ComponentName(c, AppReadService.class);
                for (String part : s.split(":")) {
                    String t = part.trim();
                    if (t.isEmpty()) continue;
                    ComponentName cn = ComponentName.unflattenFromString(t);
                    if (me.equals(cn)) return true;
                    if (t.toLowerCase(Locale.US).startsWith(pkg.toLowerCase(Locale.US) + "/") && t.endsWith("AppReadService")) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    static void start(Pending p) {
        synchronized (AppReadService.class) { pending = p; result = null; }
        final AppReadService s = self;
        if (s != null) s.h.post(() -> { s.scope(); s.kick(); });
    }

    static synchronized Pending pendingNow() { return pending; }

    static synchronized Result take() { Result r = result; result = null; return r; }

    static void cancel() {
        synchronized (AppReadService.class) { pending = null; }
        final AppReadService s = self;
        if (s != null) s.h.post(() -> { s.h.removeCallbacks(s.tick); s.hideBubble(); s.scope(); });
    }

    // ---------- service ----------

    @Override
    protected void onServiceConnected() {
        self = this;
        scope();
        kick();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (self == this) self = null;
        h.removeCallbacks(tick);
        hideBubble();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (self == this) self = null;
        h.removeCallbacks(tick);
        hideBubble();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        // reads happen on a timer; events are only used to note the taps you make to reach the balance
        Pending p = pendingNow();
        if (p == null || e == null || e.getEventType() != AccessibilityEvent.TYPE_VIEW_CLICKED) return;
        if (e.getPackageName() == null || !p.pkg.contentEquals(e.getPackageName())) return;
        if (SystemClock.elapsedRealtime() - p.lastClickAt < 1200) return;   // Ledger's own replayed tap
        if (p.stepIdx < p.steps.size()) p.stepIdx = p.steps.size();         // you took over
        String id = "", text = "";
        try {
            AccessibilityNodeInfo n = e.getSource();
            if (n != null) {
                CharSequence vid = n.getViewIdResourceName();
                id = vid == null ? "" : vid.toString();
                text = str(n.getText());
                if (text.isEmpty()) text = str(n.getContentDescription());
            }
        } catch (Exception ignored) {}
        if (text.isEmpty() && e.getText() != null && !e.getText().isEmpty()) text = str(e.getText().get(0));
        if (text.isEmpty()) text = str(e.getContentDescription());
        boolean textOk = text.length() > 0 && text.length() <= 30 && !text.matches(".*[0-9$].*") && !DANGER.matcher(text).find();
        boolean idOk = id.length() > 0 && !DANGER.matcher(id.replace('_', ' ')).find();
        if (DANGER.matcher(text).find() || (!textOk && !idOk) || p.recorded.size() + p.replayed.size() >= MAX_STEPS) {
            p.unreplayable = true;
            return;
        }
        p.recorded.add(new String[]{idOk ? id : "", textOk ? text : ""});
    }

    // ---------- the "Read now" bubble (drawn over the app; drag it by its text) ----------

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void showBubble(Pending p) {
        if (bubble != null) return;
        try {
            final WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(12), dp(10), dp(12), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xEE1B2230);
            bg.setCornerRadius(dp(14));
            bg.setStroke(dp(1), 0xFF3FB27F);
            box.setBackground(bg);
            // which Ledger account this read is for, so several accounts in one app can be told apart
            TextView head = new TextView(this);
            head.setTextColor(0xFF3FB27F);
            head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            head.setMaxWidth(dp(260));
            head.setText("Reading: " + (p.name == null || p.name.isEmpty() ? "this account" : p.name));
            box.addView(head);
            TextView t = new TextView(this);
            t.setTextColor(0xFFFFFFFF);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            t.setMaxWidth(dp(260));
            box.addView(t);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.END);
            Button stop = new Button(this);
            stop.setText("Stop");
            stop.setOnClickListener(v -> stopFromBubble());
            Button read = new Button(this);
            read.setText("Read now");
            read.setOnClickListener(v -> readNow());
            row.addView(stop);
            row.addView(read);
            box.addView(row);
            final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = (int) (getResources().getDisplayMetrics().heightPixels * 0.55f);
            final float[] start = new float[2];
            t.setOnTouchListener((v, ev) -> {
                if (ev.getAction() == MotionEvent.ACTION_DOWN) { start[0] = ev.getRawY(); start[1] = lp.y; return true; }
                if (ev.getAction() == MotionEvent.ACTION_MOVE) {
                    lp.y = Math.max(0, (int) (start[1] + ev.getRawY() - start[0]));
                    try { wm.updateViewLayout(bubble, lp); } catch (Exception ignored) {}
                    return true;
                }
                return false;
            });
            wm.addView(box, lp);
            bubble = box;
            bubbleText = t;
            bubbleLp = lp;
            bubbleSay(p, null);
        } catch (Exception ignored) { bubble = null; }
    }

    private void bubbleSay(Pending p, String msg) {
        if (bubbleText == null) return;
        if (msg == null) {
            msg = p.stepIdx < p.steps.size()
                    ? "Ledger is going to " + who(p) + " balance in " + p.appLabel + "\u2026"
                    : "Go to " + who(p) + " balance in " + p.appLabel + ", then tap Read now.";
        }
        bubbleText.setText(msg);
    }

    private static String who(Pending p) {
        return p.name == null || p.name.isEmpty() ? "the" : p.name + "'s";
    }

    private void hideBubble() {
        if (bubble == null) return;
        try { ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(bubble); } catch (Exception ignored) {}
        bubble = null;
        bubbleText = null;
        bubbleLp = null;
    }

    private void readNow() {
        Pending p = pendingNow();
        if (p == null) { hideBubble(); return; }
        p.readNow = true;
        h.removeCallbacks(tick);
        h.post(tick);
    }

    private void stopFromBubble() {
        Pending p = pendingNow();
        if (p == null) { hideBubble(); return; }
        finish(p, fail(p, "Stopped"));
    }

    /** Taps one remembered button, if exactly one on screen matches it. */
    private boolean clickStep(AccessibilityNodeInfo root, String[] st) {
        try {
            List<AccessibilityNodeInfo> hits = new ArrayList<>();
            if (!st[0].isEmpty()) {
                for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(st[0]))
                    if (n != null && n.isVisibleToUser() && (st[1].isEmpty() || st[1].equalsIgnoreCase(str(n.getText()))
                            || st[1].equalsIgnoreCase(str(n.getContentDescription())))) hits.add(n);
            }
            if (hits.isEmpty() && !st[1].isEmpty()) {
                for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(st[1]))
                    if (n != null && n.isVisibleToUser() && (st[1].equalsIgnoreCase(str(n.getText()))
                            || st[1].equalsIgnoreCase(str(n.getContentDescription())))) hits.add(n);
            }
            if (hits.size() != 1) return false;
            AccessibilityNodeInfo n = hits.get(0);
            for (int up = 0; n != null && !n.isClickable() && up < 6; up++) n = n.getParent();
            if (n == null || !n.isClickable()) return false;
            String t = str(n.getText()) + " " + str(n.getContentDescription());
            if (DANGER.matcher(t).find()) return false;
            return n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Exception e) { return false; }
    }

    private static String stepsJson(Pending p) {
        if (p.unreplayable) return null;
        JSONArray a = new JSONArray();
        for (String[] st : p.replayed) a.put(new JSONArray().put(st[0]).put(st[1]));
        for (String[] st : p.recorded) a.put(new JSONArray().put(st[0]).put(st[1]));
        return a.toString();
    }

    private static Result outcome(Pending p, List<Cand> cands, Cand pick) {
        Result r = new Result();
        r.key = p.key; r.name = p.name; r.appLabel = p.appLabel; r.url = p.url; r.slow = p.slow; r.cands = cands;
        r.steps = stepsJson(p);
        if (pick != null) { r.ok = true; r.amount = plain(pick.value); }
        else r.confirm = true;
        return r;
    }

    /** Only the app being read, or only Ledger itself when nothing is being read. */
    private void scope() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            Pending p = pendingNow();
            info.packageNames = new String[]{p != null && !p.pkg.isEmpty() ? p.pkg : getPackageName()};
            setServiceInfo(info);
        } catch (Exception ignored) {}
    }

    private void kick() {
        h.removeCallbacks(tick);
        if (pendingNow() != null) h.postDelayed(tick, TICK_MS);
    }

    private void tick() {
        Pending p = pendingNow();
        if (p == null) { hideBubble(); return; }
        long now = SystemClock.elapsedRealtime(), age = now - p.at;
        long wait = p.slow ? WAIT_MS * 2 : WAIT_MS, steady = p.slow ? STEADY_MS * 2 : STEADY_MS;
        long settle = wait + (p.slow ? SETTLE_MS * 2 : SETTLE_MS);
        if (age > TIMEOUT_MS) {
            if (p.lastCands != null && !p.lastCands.isEmpty() && choose(p, p.lastCands) == null) {
                finish(p, outcome(p, p.lastCands, null));   // let you pick from what was on screen
                return;
            }
            finish(p, fail(p, p.wasHidden
                    ? "The balance is hidden in " + p.appLabel + ". Show it there (usually by tapping it), then try again."
                    : "Couldn't find the balance on " + p.appLabel + "'s screen. Next time, go to the balance and tap Read now."));
            return;
        }
        h.postDelayed(tick, TICK_MS);
        if (age < wait && !p.readNow) return;

        AccessibilityNodeInfo root;
        try { root = getRootInActiveWindow(); } catch (Exception e) { return; }
        if (root == null || root.getPackageName() == null || !p.pkg.contentEquals(root.getPackageName())) {
            if (p.readNow) { p.readNow = false; bubbleSay(p, "Open " + p.appLabel + " to the balance first, then tap Read now."); }
            return;
        }
        showBubble(p);

        boolean[] hidden = {false};
        List<Cand> cands = scan(root, hidden);
        p.wasHidden = cands.isEmpty() && hidden[0];

        if (p.readNow) {
            p.readNow = false;
            if (cands.isEmpty()) {
                bubbleSay(p, hidden[0] ? "The balance is hidden. Tap it in " + p.appLabel + " to show it, then tap Read now."
                        : "No dollar amounts on this screen yet. Wait for it to load, then tap Read now.");
                return;
            }
            finish(p, outcome(p, cands, choose(p, cands)));
            return;
        }
        if (!cands.isEmpty()) p.lastCands = cands;

        StringBuilder b = new StringBuilder(hidden[0] ? "hidden;" : "");
        for (Cand c : cands) b.append(c.amount).append(';');
        String sig = b.toString();
        if (!sig.equals(p.lastSig)) { p.lastSig = sig; p.sigAt = now; return; }
        if (now - p.sigAt < steady) return;

        // the saved balance is on screen and settled (a $0 that may still be loading gets more time)
        Cand pick = cands.isEmpty() ? null : choose(p, cands);
        if (pick != null && (pick.value != 0 || age >= settle)) { finish(p, outcome(p, cands, pick)); return; }

        // not there yet: tap the buttons that reached the balance last time, one per settled screen
        if (p.stepIdx < p.steps.size()) {
            if (now - p.lastClickAt < steady) return;
            String[] st = p.steps.get(p.stepIdx);
            if (clickStep(root, st)) {
                p.replayed.add(st);
                p.stepIdx++;
                p.lastClickAt = now;
                p.lastSig = null;
                return;
            }
            p.stepIdx = p.steps.size();          // the app changed: you finish by hand this time
            bubbleSay(p, null);
            return;
        }

        // first read: an amount labelled "balance" that has settled is worth asking about
        if (p.firstRead() && !cands.isEmpty() && cands.get(0).score >= 10000 && age >= settle) {
            finish(p, outcome(p, cands, null));
        }
        // otherwise wait for Read now (or the time limit)
    }

    private List<Cand> scan(AccessibilityNodeInfo root, boolean[] hidden) {
        List<Cand> all = new ArrayList<>();
        walk(root, 0, new int[]{0}, all, hidden);
        Collections.sort(all, (a, b) -> b.score - a.score);
        List<Cand> top = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Cand c : all) {
            if (!seen.add(c.amount + "|" + c.id + "|" + c.label)) continue;
            c.rank = top.size();
            top.add(c);
            if (top.size() >= MAX_CANDS) break;
        }
        return top;
    }

    /** The amount picked last time: same view id, else same label, else same place in the list. */
    private static Cand choose(Pending p, List<Cand> cands) {
        if (!p.pickId.isEmpty()) {
            Cand hit = null; int n = 0;
            for (Cand c : cands) if (p.pickId.equals(c.id)) { hit = c; n++; }
            if (n == 1) return hit;
        }
        if (!p.pickLabel.isEmpty()) {
            Cand hit = null; int n = 0;
            for (Cand c : cands) if (p.pickLabel.equalsIgnoreCase(c.label)) { hit = c; n++; }
            if (n == 1) return hit;
        }
        if (p.pickId.isEmpty() && p.pickLabel.isEmpty() && p.pickRank >= 0 && p.pickRank < cands.size())
            return cands.get(p.pickRank);
        return null;
    }

    private void walk(AccessibilityNodeInfo n, int depth, int[] count, List<Cand> out, boolean[] hidden) {
        if (n == null || depth > MAX_DEPTH || ++count[0] > MAX_NODES) return;
        if (n.isVisibleToUser()) {
            String t = str(n.getText());
            if (t.isEmpty()) t = str(n.getContentDescription());
            if (!t.isEmpty() && t.length() <= 80) {
                if (HIDDEN.matcher(t).matches()) hidden[0] = true;
                else money(n, t, out);
            }
        }
        int k = n.getChildCount();
        for (int i = 0; i < k; i++) {
            AccessibilityNodeInfo c;
            try { c = n.getChild(i); } catch (Exception e) { continue; }
            walk(c, depth + 1, count, out, hidden);
        }
    }

    private void money(AccessibilityNodeInfo n, String t, List<Cand> out) {
        String amount, rest = "";
        Matcher m = MONEY.matcher(t);
        if (m.matches()) amount = t;
        else {
            Matcher f = MONEY_IN.matcher(t);
            if (!f.find()) return;
            amount = f.group();
            if (f.find()) return;  // two amounts in one line: not a balance
            rest = t.replace(amount, " ").replaceAll("[,:\\s]+", " ").trim();
        }
        double v = value(amount);
        if (Double.isNaN(v)) return;
        Cand c = new Cand();
        c.amount = amount.trim();
        c.value = v;
        CharSequence id = n.getViewIdResourceName();
        c.id = id == null ? "" : id.toString();
        c.label = rest.length() > 0 && rest.length() <= 40 ? rest : label(n);
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        c.score = Math.max(0, r.height());
        String ctx = (c.label + " " + c.id).toLowerCase(Locale.US);
        if (ctx.contains("balance")) c.score += 10000;
        out.add(c);
    }

    /** A short text next to the amount (its siblings), like "Balance". */
    private static String label(AccessibilityNodeInfo n) {
        try {
            AccessibilityNodeInfo p = n.getParent();
            if (p == null) return "";
            String d = str(p.getContentDescription());
            int k = Math.min(p.getChildCount(), 12);
            for (int i = 0; i < k; i++) {
                AccessibilityNodeInfo c = p.getChild(i);
                if (c == null) continue;
                String t = str(c.getText());
                if (t.isEmpty() || t.length() > 40 || t.indexOf('$') >= 0) continue;
                return t;
            }
            if (!d.isEmpty() && d.length() <= 40 && d.indexOf('$') < 0) return d;
        } catch (Exception ignored) {}
        return "";
    }

    private static String str(CharSequence s) { return s == null ? "" : s.toString().trim(); }

    static double value(String amount) {
        String s = amount.replace("−", "-");
        boolean neg = s.contains("-") || (s.contains("(") && s.contains(")"));
        s = s.replaceAll("[^0-9.]", "");
        try {
            double v = Double.parseDouble(s);
            return neg ? -v : v;
        } catch (Exception e) { return Double.NaN; }
    }

    static String plain(double v) { return String.format(Locale.US, "%.2f", v); }

    private static Result fail(Pending p, String msg) {
        Result r = new Result();
        r.key = p.key; r.name = p.name; r.appLabel = p.appLabel; r.url = p.url; r.slow = p.slow; r.msg = msg;
        return r;
    }

    private void finish(Pending p, Result r) {
        synchronized (AppReadService.class) {
            if (pending != p) return;
            pending = null;
            result = r;
        }
        h.removeCallbacks(tick);
        hideBubble();
        scope();
        // back to Ledger (an accessibility service may start an activity from the background)
        Intent back = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try { startActivity(back); } catch (Exception ignored) {}
    }

    // ---------- per-account settings, on this phone only (no-backup folder) ----------
    // {"cash:123":{"mode":"app"|"site","on":true,"pickId":"","pickLabel":"","pickRank":0,
    //              "lastAt":0,"lastOk":true,"lastMsg":""}}  — never an amount.

    private static File storeFile(Context c) { return new File(c.getNoBackupFilesDir(), "appread.json"); }

    static synchronized JSONObject load(Context c) {
        try {
            File f = storeFile(c);
            if (!f.exists()) return new JSONObject();
            try (FileInputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                return new JSONObject(new String(b.toByteArray(), StandardCharsets.UTF_8));
            }
        } catch (Exception e) { return new JSONObject(); }
    }

    static synchronized void save(Context c, JSONObject o) {
        try {
            File f = storeFile(c), tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
        } catch (Exception ignored) {}
    }

    interface Edit { void apply(JSONObject entry) throws Exception; }

    static synchronized void edit(Context c, String key, Edit e) {
        try {
            JSONObject all = load(c);
            JSONObject a = all.optJSONObject(key);
            if (a == null) a = new JSONObject();
            e.apply(a);
            if (a.length() == 0) all.remove(key); else all.put(key, a);
            save(c, all);
        } catch (Exception ignored) {}
    }
}
