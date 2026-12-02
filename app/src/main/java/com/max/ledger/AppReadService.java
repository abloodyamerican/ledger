package com.max.ledger;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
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
 * - It reads only while a read is pending (started by a tap in Ledger), for at most a minute.
 * - Nothing it sees is logged or written to disk. Only the amount goes back to the page.
 */
public class AppReadService extends AccessibilityService {

    static final class Cand {
        String amount, id = "", label = "";
        double value;
        int score, rank;
    }

    static final class Pending {
        String key = "", name = "", pkg = "", appLabel = "", pickId = "", pickLabel = "";
        int pickRank = -1;
        long at;
        // touched only on the service's main thread
        String lastSig;
        long sigAt;
    }

    static final class Result {
        String key = "", name = "", appLabel = "", amount = "", msg = "";
        boolean ok, confirm;
        List<Cand> cands = new ArrayList<>();
    }

    private static final long WAIT_MS = 1500, TIMEOUT_MS = 60000, TICK_MS = 600, STEADY_MS = 900;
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
        if (s != null) s.h.post(() -> { s.h.removeCallbacks(s.tick); s.scope(); });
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
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (self == this) self = null;
        h.removeCallbacks(tick);
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        // reads happen on a timer while a read is pending, not per event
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
        if (p == null) return;
        long now = SystemClock.elapsedRealtime(), age = now - p.at;
        if (age > TIMEOUT_MS) {
            finish(p, fail(p, p.lastSig == null
                    ? "Couldn't find the balance on " + p.appLabel + "'s screen. Open it to where the balance shows, then try again."
                    : "The amounts on " + p.appLabel + " kept changing, so nothing was saved."));
            return;
        }
        h.postDelayed(tick, TICK_MS);
        if (age < WAIT_MS) return;

        AccessibilityNodeInfo root;
        try { root = getRootInActiveWindow(); } catch (Exception e) { return; }
        if (root == null || root.getPackageName() == null || !p.pkg.contentEquals(root.getPackageName())) return;

        List<Cand> cands = new ArrayList<>();
        boolean[] hidden = {false};
        walk(root, 0, new int[]{0}, cands, hidden);

        String sig;
        if (cands.isEmpty()) {
            if (!hidden[0]) return;
            sig = "hidden";
        } else {
            Collections.sort(cands, (a, b) -> b.score - a.score);
            List<Cand> top = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Cand c : cands) {
                if (!seen.add(c.amount + "|" + c.id + "|" + c.label)) continue;
                c.rank = top.size();
                top.add(c);
                if (top.size() >= MAX_CANDS) break;
            }
            cands = top;
            StringBuilder b = new StringBuilder();
            for (Cand c : cands) b.append(c.amount).append(';');
            sig = b.toString();
        }
        if (!sig.equals(p.lastSig)) { p.lastSig = sig; p.sigAt = now; return; }
        if (now - p.sigAt < STEADY_MS) return;

        if (cands.isEmpty()) {
            finish(p, fail(p, "The balance is hidden in " + p.appLabel + ". Show it there (usually by tapping it), then try again."));
            return;
        }
        Result r = new Result();
        r.key = p.key; r.name = p.name; r.appLabel = p.appLabel; r.cands = cands;
        Cand pick = choose(p, cands);
        if (pick != null) { r.ok = true; r.amount = plain(pick.value); }
        else r.confirm = true;
        finish(p, r);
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
        r.key = p.key; r.name = p.name; r.appLabel = p.appLabel; r.msg = msg;
        return r;
    }

    private void finish(Pending p, Result r) {
        synchronized (AppReadService.class) {
            if (pending != p) return;
            pending = null;
            result = r;
        }
        h.removeCallbacks(tick);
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
