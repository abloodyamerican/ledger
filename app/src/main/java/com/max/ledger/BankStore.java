package com.max.ledger;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.Iterator;
import java.util.Locale;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Auto update: saved bank logins and where each balance sits on its site.
 *
 * Lives in one file in the app's no-backup folder (never in Google backup, device transfer,
 * Ledger's own backups, the Drive budget snapshot or the page's storage). User names and
 * passwords are encrypted with an Android Keystore key that only works for 30 seconds after
 * you unlock with your fingerprint or screen lock, so the file alone is useless.
 *
 * {"logins":{"<id>":{"host":"bank.com","u":"iv:ct","p":"iv:ct",
 *                    "qa":[{"h":"<hash of the question>","q":"iv:ct","a":"iv:ct"}]}},
 *  "sites":{"bank.com":{"codes":"tap"|"auto"|"off","sender":"<bank's texting number>"}},
 *  "accounts":{"cash:123":{"lid":"<id>","url":"https://…","host":"bank.com","hosts":[],
 *                          "anchor":{…}|null,"pageUrl":"…","lastAt":0,"lastOk":true,"lastMsg":""}}}
 *
 * Both the Ledger screen and the auto-update screen (a separate process) use this, so it
 * always reads the file fresh instead of caching it.
 */
final class BankStore {

    private static final String FILE = "bank.json";
    private static final String ALIAS = "ledger_bank_login";
    static final int AUTH_SECONDS = 30;

    private final File file;

    BankStore(Context ctx) {
        file = new File(ctx.getApplicationContext().getNoBackupFilesDir(), FILE);
    }

    // ---------- file ----------
    synchronized JSONObject load() {
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), 2_000_000)];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            JSONObject o = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
            if (o.optJSONObject("logins") == null) o.put("logins", new JSONObject());
            if (o.optJSONObject("accounts") == null) o.put("accounts", new JSONObject());
            if (o.optJSONObject("sites") == null) o.put("sites", new JSONObject());
            return o;
        } catch (Exception e) {
            JSONObject o = new JSONObject();
            try { o.put("logins", new JSONObject()).put("accounts", new JSONObject()).put("sites", new JSONObject()); } catch (Exception ignored) {}
            return o;
        }
    }

    synchronized boolean save(JSONObject o) {
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Exception e) {
            tmp.delete();
            return false;
        }
        return tmp.renameTo(file);
    }

    JSONObject account(String key) {
        JSONObject a = load().optJSONObject("accounts").optJSONObject(key);
        return a;
    }

    void putAccount(String key, JSONObject acct) {
        JSONObject o = load();
        try { o.getJSONObject("accounts").put(key, acct); } catch (Exception ignored) {}
        save(o);
    }

    /** Turns auto update off for one account; drops its login when no other account uses it. */
    void forget(String key) {
        JSONObject o = load();
        JSONObject accts = o.optJSONObject("accounts"), logins = o.optJSONObject("logins");
        JSONObject gone = accts.optJSONObject(key);
        accts.remove(key);
        if (gone != null) {
            String lid = gone.optString("lid", "");
            if (!lid.isEmpty() && !loginUsed(accts, lid)) logins.remove(lid); // its security answers go with it
            String host = gone.optString("host", "");
            boolean used = false;
            Iterator<String> it = accts.keys();
            while (it.hasNext()) { JSONObject a = accts.optJSONObject(it.next()); if (a != null && host.equals(a.optString("host"))) used = true; }
            if (!used) o.optJSONObject("sites").remove(host);
        }
        save(o);
    }

    private static boolean loginUsed(JSONObject accts, String lid) {
        Iterator<String> it = accts.keys();
        while (it.hasNext()) {
            JSONObject a = accts.optJSONObject(it.next());
            if (a != null && lid.equals(a.optString("lid"))) return true;
        }
        return false;
    }

    boolean anyAccounts() { return load().optJSONObject("accounts").length() > 0; }

    /** True when another account on the same site still has auto update on. */
    boolean hostInUse(String host) {
        JSONObject accts = load().optJSONObject("accounts");
        Iterator<String> it = accts.keys();
        while (it.hasNext()) {
            JSONObject a = accts.optJSONObject(it.next());
            if (a != null && host.equals(a.optString("host"))) return true;
        }
        return false;
    }

    /** A saved login for this site, from another account (for "use the same login"). */
    String loginForHost(String host) {
        JSONObject o = load();
        Iterator<String> it = o.optJSONObject("logins").keys();
        while (it.hasNext()) {
            String lid = it.next();
            JSONObject l = o.optJSONObject("logins").optJSONObject(lid);
            if (l != null && host.equals(l.optString("host"))) return lid;
        }
        return null;
    }

    boolean hasLogin(String lid) {
        return lid != null && !lid.isEmpty() && load().optJSONObject("logins").has(lid);
    }

    /** Encrypts and saves a login. Call within 30 s of unlocking. Returns its id. */
    String saveLogin(String host, String user, String pass) throws Exception {
        String u = enc(user), p = enc(pass);
        String lid = UUID.randomUUID().toString().substring(0, 12);
        JSONObject o = load();
        o.getJSONObject("logins").put(lid, new JSONObject().put("host", host).put("u", u).put("p", p));
        if (!save(o)) throw new Exception("couldn't save");
        return lid;
    }

    /** {user, password}. Call within 30 s of unlocking. */
    String[] readLogin(String lid) throws Exception {
        JSONObject l = load().optJSONObject("logins").optJSONObject(lid);
        if (l == null) return null;
        return new String[]{dec(l.getString("u")), dec(l.getString("p"))};
    }

    // ---------- texted passcodes (per site; no secrets here) ----------
    /** {codes: "tap" (default) | "auto" | "off", sender: "" or the bank's texting number}. */
    JSONObject site(String host) {
        JSONObject s = load().optJSONObject("sites").optJSONObject(host == null ? "" : host);
        JSONObject out = new JSONObject();
        try {
            String c = s == null ? "tap" : s.optString("codes", "tap");
            out.put("codes", c.equals("auto") || c.equals("off") ? c : "tap");
            out.put("sender", s == null ? "" : s.optString("sender", ""));
        } catch (Exception ignored) {}
        return out;
    }

    void putSite(String host, String codes, String sender) {
        JSONObject o = load();
        try { o.getJSONObject("sites").put(host, new JSONObject().put("codes", codes).put("sender", sender == null ? "" : sender)); } catch (Exception ignored) {}
        save(o);
    }

    // ---------- security questions (encrypted with the login) ----------
    /** "What was your first pet's name?" and "what was your first pets name" match. */
    static String norm(String q) {
        String s = Normalizer.normalize(q == null ? "" : q, Normalizer.Form.NFKD).toLowerCase(Locale.US);
        return s.replaceAll("[^a-z0-9]+", " ").trim();
    }

    static String qhash(String q) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(norm(q).getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 12; i++) b.append(String.format("%02x", d[i]));
            return b.toString();
        } catch (Exception e) {
            return norm(q);
        }
    }

    int questionCount(String lid) {
        JSONObject l = load().optJSONObject("logins").optJSONObject(lid == null ? "" : lid);
        JSONArray qa = l == null ? null : l.optJSONArray("qa");
        return qa == null ? 0 : qa.length();
    }

    /** [{h, q, a}] decrypted. Call within 30 s of unlocking. */
    JSONArray readQuestions(String lid) throws Exception {
        JSONArray out = new JSONArray();
        JSONObject l = load().optJSONObject("logins").optJSONObject(lid == null ? "" : lid);
        JSONArray qa = l == null ? null : l.optJSONArray("qa");
        if (qa == null) return out;
        for (int i = 0; i < qa.length(); i++) {
            JSONObject e = qa.optJSONObject(i);
            if (e == null) continue;
            out.put(new JSONObject().put("h", e.optString("h")).put("q", dec(e.getString("q"))).put("a", dec(e.getString("a"))));
        }
        return out;
    }

    /** Saves (or replaces) one question's answer. Call within 30 s of unlocking. */
    void saveQuestion(String lid, String question, String answer) throws Exception {
        String h = qhash(question), q = enc(question), a = enc(answer);
        JSONObject o = load();
        JSONObject l = o.getJSONObject("logins").optJSONObject(lid);
        if (l == null) throw new Exception("no saved login");
        JSONArray old = l.optJSONArray("qa"), qa = new JSONArray();
        if (old != null) for (int i = 0; i < old.length(); i++) {
            JSONObject e = old.optJSONObject(i);
            if (e != null && !h.equals(e.optString("h"))) qa.put(e);
        }
        qa.put(new JSONObject().put("h", h).put("q", q).put("a", a));
        l.put("qa", qa);
        if (!save(o)) throw new Exception("couldn't save");
    }

    void deleteQuestion(String lid, String h) {
        JSONObject o = load();
        JSONObject l = o.optJSONObject("logins").optJSONObject(lid == null ? "" : lid);
        JSONArray old = l == null ? null : l.optJSONArray("qa");
        if (old == null) return;
        JSONArray qa = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject e = old.optJSONObject(i);
            if (e != null && !h.equals(e.optString("h"))) qa.put(e);
        }
        try { l.put("qa", qa); } catch (Exception ignored) {}
        save(o);
    }

    /** Drops every saved login (the key itself was lost or reset); accounts keep their balance spot. */
    void dropAllLogins() {
        JSONObject o = load();
        try { o.put("logins", new JSONObject()); } catch (Exception ignored) {}
        JSONObject accts = o.optJSONObject("accounts");
        Iterator<String> it = accts.keys();
        while (it.hasNext()) {
            JSONObject a = accts.optJSONObject(it.next());
            if (a != null) a.remove("lid");
        }
        save(o);
        dropKey();
    }

    /** What the Ledger page may know: never user names or passwords. */
    String status() {
        JSONObject o = load(), out = new JSONObject();
        JSONObject accts = o.optJSONObject("accounts"), logins = o.optJSONObject("logins");
        Iterator<String> it = accts.keys();
        try {
            while (it.hasNext()) {
                String k = it.next();
                JSONObject a = accts.optJSONObject(k);
                if (a == null) continue;
                out.put(k, new JSONObject()
                        .put("site", a.optString("host"))
                        .put("login", logins.has(a.optString("lid", "-")))
                        .put("trained", a.optJSONObject("anchor") != null || a.optBoolean("l4ok", false))
                        .put("lastAt", a.optLong("lastAt", 0))
                        .put("lastOk", a.optBoolean("lastOk", false))
                        .put("lastMsg", a.optString("lastMsg", "")));
            }
        } catch (Exception ignored) {}
        return out.toString();
    }

    // ---------- sites ----------
    /** https URL for a site link ("bank.com" → "https://bank.com"); null if it can't be one. */
    static String httpsUrl(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if (!s.matches("(?i)^[a-z][a-z0-9+.\\-]*://.*")) s = "https://" + s;
        Uri u = Uri.parse(s);
        String sch = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        if (sch.equals("http")) u = u.buildUpon().scheme("https").build();
        else if (!sch.equals("https")) return null;
        if (u.getHost() == null || !u.getHost().contains(".")) return null;
        return u.toString();
    }

    /** The site a login belongs to: host without "www." ("www.bank.com" → "bank.com"). */
    static String siteOf(String url) {
        try {
            String h = Uri.parse(url).getHost();
            if (h == null) return null;
            h = h.toLowerCase();
            return h.startsWith("www.") ? h.substring(4) : h;
        } catch (Exception e) {
            return null;
        }
    }

    /** Hosts the login may be typed on: the site itself plus any you trusted on the screen. */
    static JSONArray hostsOf(JSONObject acct) {
        JSONArray out = new JSONArray();
        out.put(acct.optString("host"));
        JSONArray extra = acct.optJSONArray("hosts");
        if (extra != null) for (int i = 0; i < extra.length(); i++) out.put(extra.optString(i));
        return out;
    }

    // ---------- crypto ----------
    static String enc(String plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    static String dec(String v) throws Exception {
        String[] p = v.split(":", 2);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(p[0], Base64.NO_WRAP)));
        return new String(c.doFinal(Base64.decode(p[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    /** Makes the lock key now if it isn't there yet (needs no unlock). */
    static void ensureKey() throws Exception { key(); }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                // a new fingerprint shouldn't wipe your logins; unlocking is still required every time
                .setInvalidatedByBiometricEnrollment(false);
        if (Build.VERSION.SDK_INT >= 30) {
            b.setUserAuthenticationParameters(AUTH_SECONDS,
                    KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL);
        } else {
            b.setUserAuthenticationValidityDurationSeconds(AUTH_SECONDS);
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(b.build());
        return kg.generateKey();
    }

    static void dropKey() {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS);
        } catch (Exception ignored) {}
    }
}
