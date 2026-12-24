package com.max.ledger;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.app.AlertDialog;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.pdf.PdfRenderer;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.Settings;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.window.OnBackInvokedDispatcher;

import androidx.core.content.FileProvider;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanner;
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int FILE_REQ = 42;        // <input type=file> (profile photo, restore file)
    private static final int SAVE_REQ = 43;        // "Save to file" picker
    private static final int SCAN_CAMERA_REQ = 44; // scan: take a photo
    private static final int SCAN_FILE_REQ = 45;   // scan: photo or PDF from the device
    private static final int SNAP_MD_REQ = 46;     // budget snapshot: where the Markdown file goes
    private static final int SNAP_JSON_REQ = 47;   // budget snapshot: where the JSON file goes
    private static final int SCAN_DOC_REQ = 48;    // scan: ML Kit document scanner (auto-crop)
    private static final int RECEIPT_ZIP_REQ = 49; // receipts: where the "with photos" zip goes
    private static final int BANK_REQ = 50;        // auto update balances screen

    /** Receipt photos live in the app's private folder (files/receipts), never in the page's storage. */
    static final String RECEIPT_DIR = "receipts";
    private static final Pattern RECEIPT_NAME = Pattern.compile("rc-\\d{10,16}\\.jpg");
    private static final int RECEIPT_EDGE = 1600, THUMB_EDGE = 240;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    /** Automatic backups go to Documents/Ledger (visible in My Files, kept after uninstall). */
    static final String BACKUP_DIR = "Ledger";
    static final int BACKUPS_KEPT = 14, MONTH_CLOSES_KEPT = 6;
    private static final int SCAN_MAX_EDGE = 2600; // px; plenty for OCR, keeps memory low
    private static final int PDF_MAX_PAGES = 3;

    private WebView wv;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingSaveText;   // backup text waiting for the user to pick a place
    private String cameraPath;        // temp photo for a camera scan
    private volatile boolean scanKeep = false; // receipts keep their photo; paystubs don't
    /** The last scanned paystub's pages (JPEG), only in memory, so the teaching screen can show them. */
    private final List<byte[]> scanPages = Collections.synchronizedList(new ArrayList<>());
    private String pendingZipJson;    // receipt records waiting for the user to pick where the zip goes
    private Uri pendingSnapMd;        // Markdown file picked, waiting for the JSON pick
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService aiExec = Executors.newSingleThreadExecutor(); // Claude calls, so a slow answer never holds up backups or scans
    private volatile boolean aiBusy = false;
    private boolean bankBusy = false;        // the auto update screen is open
    private boolean pageReady = false;       // ledger.html has loaded (results wait for it)
    private String pendingBankResult;        // auto update result that came back before the page loaded
    private String[] appAfterEnable;         // {key,url,name}: read this app once the balance reader is turned on
    private long appAfterAt;
    private AlertDialog appDialog;           // the balance reader setup dialog, so it never stacks
    private String appLabelLast = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            cameraPath = savedInstanceState.getString("cameraPath");
            scanKeep = savedInstanceState.getBoolean("scanKeep", false);
            String pm = savedInstanceState.getString("pendingSnapMd");
            if (pm != null) pendingSnapMd = Uri.parse(pm);
        }

        Notify.ensureChannel(this);
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        wv = new WebView(this);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false); // the app page is an asset; it never needs other files
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                if (pendingBankResult != null) { bankReply(pendingBankResult); pendingBankResult = null; }
            }
        });

        // Alerts/confirms + the file picker for <input type=file> (photo, restore from file).
        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                boolean imagesOnly = true;
                String[] types = params.getAcceptTypes();
                if (types == null || types.length == 0) imagesOnly = false;
                else for (String t : types) if (t == null || !t.startsWith("image/")) imagesOnly = false;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType(imagesOnly ? "image/*" : "*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, imagesOnly ? "Choose photo" : "Choose file"), FILE_REQ);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        wv.addJavascriptInterface(new Bridge(), "Android");
        wv.setBackgroundColor(0xFF0C0F14);

        // Keep content out from under the status bar / gesture bar (Android 15+ edge-to-edge)
        wv.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
            return insets;
        });

        wv.loadUrl("file:///android_asset/ledger.html");
        setContentView(wv);

        // Back closes the open sheet first. Android 13+ uses the new back callback
        // (on Android 16, onBackPressed is no longer called at all).
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }

        scheduleDaily(this);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (cameraPath != null) out.putString("cameraPath", cameraPath);
        out.putBoolean("scanKeep", scanKeep);
        if (pendingSnapMd != null) out.putString("pendingSnapMd", pendingSnapMd.toString());
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { handleBack(); }

    private void handleBack() {
        if (wv == null) { moveTaskToBack(true); return; }
        wv.evaluateJavascript("(window.ledgerBack&&window.ledgerBack())?1:0", res -> {
            if (!"1".equals(res)) moveTaskToBack(true); // nothing open: leave like Home
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkAppRead();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override
    protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == FILE_REQ) {
            if (fileCallback != null) {
                Uri[] out = null;
                if (result == RESULT_OK && data != null && data.getData() != null)
                    out = new Uri[]{ data.getData() };
                fileCallback.onReceiveValue(out);
                fileCallback = null;
            }
        } else if (req == SAVE_REQ) {
            final String text = pendingSaveText;
            pendingSaveText = null;
            if (result != RESULT_OK || data == null || data.getData() == null || text == null) {
                js("window.ledgerBackupStatus&&window.ledgerBackupStatus(" + JSONObject.quote("Save cancelled") + ")");
                return;
            }
            final Uri uri = data.getData();
            io.execute(() -> {
                String msg;
                try (OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                    if (os == null) throw new Exception("couldn't open the file");
                    os.write(text.getBytes(StandardCharsets.UTF_8));
                    msg = "✓ Backup saved";
                } catch (Exception e) {
                    msg = "✗ Couldn't save: " + e.getMessage();
                }
                js("window.ledgerBackupStatus&&window.ledgerBackupStatus(" + JSONObject.quote(msg) + ")");
            });
        } else if (req == SNAP_MD_REQ) {
            if (result != RESULT_OK || data == null || data.getData() == null) {
                snapStatus(false, "Cancelled. Nothing changed.");
                return;
            }
            Uri md = data.getData();
            keepAccess(md, data.getFlags());
            pendingSnapMd = md;
            // second pick: the picker opens in the same folder, so it's usually one tap
            snapPick(SNAP_JSON_REQ, "application/json", "ledger-budget.json");
        } else if (req == SNAP_JSON_REQ) {
            Uri md = pendingSnapMd;
            pendingSnapMd = null;
            if (result != RESULT_OK || data == null || data.getData() == null || md == null) {
                if (md != null) dropAccess(md);
                snapStatus(false, "Cancelled. Nothing changed.");
                return;
            }
            Uri json = data.getData();
            keepAccess(json, data.getFlags());
            Uri oldMd = snapUri("snapMd"), oldJson = snapUri("snapJson");
            snapPrefs().edit()
                    .putString("snapMd", md.toString()).putString("snapMdName", displayName(md, "ledger-budget.md"))
                    .putString("snapJson", json.toString()).putString("snapJsonName", displayName(json, "ledger-budget.json"))
                    .apply();
            if (oldMd != null && !oldMd.equals(md)) dropAccess(oldMd);
            if (oldJson != null && !oldJson.equals(json)) dropAccess(oldJson);
            // the page writes the first snapshot right away
            js("window.ledgerSnapshotPicked&&window.ledgerSnapshotPicked()");
        } else if (req == SCAN_CAMERA_REQ) {
            final String path = cameraPath;
            cameraPath = null;
            if (result != RESULT_OK || path == null || !new File(path).exists() || new File(path).length() == 0) {
                if (path != null) new File(path).delete();
                scanReply("{\"cancel\":true}");
                return;
            }
            final boolean keep = scanKeep;
            io.execute(() -> runScan(Collections.singletonList(Uri.fromFile(new File(path))), false,
                    Collections.singletonList(new File(path)), keep));
        } else if (req == SCAN_FILE_REQ) {
            if (result != RESULT_OK || data == null || data.getData() == null) {
                scanReply("{\"cancel\":true}");
                return;
            }
            final Uri uri = data.getData();
            final String type = getContentResolver().getType(uri);
            final boolean pdf = "application/pdf".equals(type)
                    || uri.toString().toLowerCase().endsWith(".pdf");
            final boolean keep = scanKeep;
            io.execute(() -> runScan(Collections.singletonList(uri), pdf, null, keep));
        } else if (req == SCAN_DOC_REQ) {
            GmsDocumentScanningResult r = null;
            if (result == RESULT_OK && data != null) {
                try { r = GmsDocumentScanningResult.fromActivityResultIntent(data); } catch (Exception ignored) {}
            }
            final List<Uri> uris = new ArrayList<>();
            final List<File> temp = new ArrayList<>();
            if (r != null && r.getPages() != null) {
                for (GmsDocumentScanningResult.Page pg : r.getPages()) {
                    Uri u = pg.getImageUri();
                    if (u == null) continue;
                    uris.add(u);
                    // the scanner writes its pages into our cache; clear them once read
                    if ("file".equals(u.getScheme()) && u.getPath() != null && u.getPath().startsWith(getCacheDir().getAbsolutePath()))
                        temp.add(new File(u.getPath()));
                }
            }
            if (uris.isEmpty()) { scanReply("{\"cancel\":true}"); return; }
            final boolean keep = scanKeep;
            io.execute(() -> runScan(uris, false, temp, keep));
        } else if (req == BANK_REQ) {
            bankBusy = false;
            String r = data == null ? null : data.getStringExtra(BankSyncActivity.RESULT);
            if (r == null) r = "{\"results\":[]}";
            if (pageReady) bankReply(r); else pendingBankResult = r;
        } else if (req == RECEIPT_ZIP_REQ) {
            final String json = pendingZipJson;
            pendingZipJson = null;
            if (result != RESULT_OK || data == null || data.getData() == null || json == null) {
                receiptExportStatus("Export cancelled.");
                return;
            }
            final Uri uri = data.getData();
            io.execute(() -> writeReceiptZip(uri, json));
        }
    }

    // ---------- auto update balances ----------
    private static String bankItems(String key, String url, String name) {
        try {
            return new JSONArray().put(new JSONObject().put("key", key).put("url", url == null ? "" : url)
                    .put("name", name == null ? "" : name)).toString();
        } catch (Exception e) { return "[]"; }
    }

    private void bankOpen(final String mode, final String items, final boolean teach) {
        runOnUiThread(() -> {
            if (bankBusy) return;
            bankBusy = true;
            Intent i = new Intent(this, BankSyncActivity.class)
                    .putExtra(BankSyncActivity.MODE, mode)
                    .putExtra(BankSyncActivity.ITEMS, items == null ? "[]" : items)
                    .putExtra(BankSyncActivity.TEACH, teach);
            try { startActivityForResult(i, BANK_REQ); } catch (Exception e) { bankBusy = false; }
        });
    }

    // ---------- auto update from an app (AppReadService reads its screen) ----------
    private static final class LinkTarget {
        Intent intent;        // what tapping the link opens, null if Ledger won't open it
        String pkg;           // the app it opens, null for a website
        String label = "";
        boolean web;          // http or https link
        boolean installed;
    }

    private Set<String> browserPkgs() {
        Set<String> s = new HashSet<>();
        try {
            Intent b = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE);
            for (ResolveInfo r : getPackageManager().queryIntentActivities(b, PackageManager.MATCH_ALL))
                if (r.activityInfo != null) s.add(r.activityInfo.packageName);
        } catch (Exception ignored) {}
        return s;
    }

    /** Works out whether a link opens an app or a website. forceApp: pick an app that
     *  claims the link even when Android would open it in the browser. */
    private LinkTarget linkTarget(String url, boolean forceApp) {
        LinkTarget t = new LinkTarget();
        if (url == null || url.trim().isEmpty()) return t;
        url = url.trim();
        try {
            Uri u0 = Uri.parse(url);
            String sch = u0.getScheme() == null ? "" : u0.getScheme().toLowerCase(Locale.US);
            if (sch.isEmpty()) { url = "https://" + url; sch = "https"; }
            switch (sch) {
                case "javascript": case "file": case "content": case "data": case "about": case "blob":
                case "mailto": case "tel": case "sms": case "smsto": case "market":
                    return t;
            }
            t.web = sch.equals("http") || sch.equals("https");
            Intent i;
            if (sch.equals("intent")) {
                i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                i.setComponent(null);
                i.setSelector(null);
                i.setFlags(0);
                i.setClipData(null);
                i.replaceExtras((Bundle) null);
                i.setAction(Intent.ACTION_VIEW);
            } else {
                i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            }
            i.addCategory(Intent.CATEGORY_BROWSABLE);
            PackageManager pm = getPackageManager();
            Set<String> br = browserPkgs();
            String me = getPackageName(), pkg = i.getPackage();
            if (pkg == null) {
                ResolveInfo d = pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY);
                String dp = d == null || d.activityInfo == null ? null : d.activityInfo.packageName;
                if (dp != null && !dp.equals("android") && !br.contains(dp) && !dp.equals(me)) pkg = dp;
                else if (dp == null || dp.equals("android") || forceApp || !t.web) {
                    List<String> apps = new ArrayList<>();
                    for (ResolveInfo r : pm.queryIntentActivities(i, forceApp ? PackageManager.MATCH_ALL : PackageManager.MATCH_DEFAULT_ONLY)) {
                        String rp = r.activityInfo == null ? null : r.activityInfo.packageName;
                        if (rp != null && !br.contains(rp) && !rp.equals(me) && !rp.equals("android") && !apps.contains(rp)) apps.add(rp);
                    }
                    if (apps.size() == 1 || (forceApp && !apps.isEmpty())) pkg = apps.get(0);
                }
            }
            if (pkg != null && (br.contains(pkg) || pkg.equals(me))) pkg = null;
            if (pkg != null) {
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    t.installed = true;
                    t.label = String.valueOf(pm.getApplicationLabel(ai));
                } catch (Exception e) { t.installed = false; }
            }
            t.pkg = pkg;
            t.intent = i;
        } catch (Exception ignored) { t.intent = null; t.pkg = null; }
        return t;
    }

    private void appStart(String key, String url, String name) { appStart(key, url, name, false, false); }

    private void appStart(String key, String url, String name, boolean force) { appStart(key, url, name, force, false); }

    /** force: read even if Android doesn't report the reader as on (some phones don't).
     *  slow: a second try that waits longer for the app to load. */
    private void appStart(String key, String url, String name, boolean force, boolean slow) {
        LinkTarget t = linkTarget(url, true);
        String nm = name == null || name.isEmpty() ? "this account" : name;
        if (t.intent == null || t.pkg == null) {
            appDeliver(appFail(key, t.web ? "This link opens a website, and no installed app claims it. Switch it to Website."
                    : "No app on this phone opens this link."));
            return;
        }
        if (!t.installed) { appDeliver(appFail(key, "The app for this link isn't installed.")); return; }
        if (!force && !AppReadService.enabled(this)) {
            boolean again = appAfterEnable != null;
            appAfterEnable = new String[]{key, url, name == null ? "" : name};
            appAfterAt = SystemClock.elapsedRealtime();
            appExplain(t.label, again);
            return;
        }
        JSONObject a = AppReadService.load(this).optJSONObject(key);
        AppReadService.Pending p = new AppReadService.Pending();
        p.key = key;
        p.name = nm;
        p.pkg = t.pkg;
        p.appLabel = t.label.isEmpty() ? "the app" : t.label;
        if (a != null) {
            p.pickId = a.optString("pickId", "");
            p.pickLabel = a.optString("pickLabel", "");
            p.pickRank = a.optInt("pickRank", -1);
            JSONArray st = a.optJSONArray("steps");
            if (st != null) p.setSteps(st.toString());
        }
        p.url = url == null ? "" : url;
        p.slow = slow;
        p.at = SystemClock.elapsedRealtime();
        AppReadService.start(p);
        Intent i = new Intent(t.intent).setPackage(t.pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); return; } catch (Exception ignored) {}
        Intent l = getPackageManager().getLaunchIntentForPackage(t.pkg);
        if (l != null) {
            try { startActivity(l.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return; } catch (Exception ignored) {}
        }
        AppReadService.cancel();
        appDeliver(appFail(key, "Couldn't open " + p.appLabel + "."));
    }

    private void appExplain(String label, boolean again) {
        if (appDialog != null && appDialog.isShowing()) appDialog.dismiss();
        if (label != null && !label.isEmpty()) appLabelLast = label;
        String app = appLabelLast.isEmpty() ? "the app" : appLabelLast;
        if (again) {
            // came back and Android still doesn't report it on: don't show the same steps forever
            appDialog = new AlertDialog.Builder(this)
                    .setTitle("Is Ledger balance reader on?")
                    .setMessage("Android isn't telling Ledger that it's on yet.\n\n"
                            + "If it already shows On in Accessibility settings, tap Try anyway and Ledger opens " + app + " and reads it.\n\n"
                            + "If it isn't on yet, tap Open settings, then Installed apps, Ledger balance reader, and turn it on.")
                    .setPositiveButton("Try anyway", (d, w) -> {
                        String[] a = appAfterEnable;
                        appAfterEnable = null;
                        if (a != null) appStart(a[0], a[1], a[2], true);
                    })
                    .setNeutralButton("Open settings", (d, w) -> {
                        try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); } catch (Exception ignored) {}
                    })
                    .setNegativeButton("Cancel", (d, w) -> appAfterEnable = null)
                    .setOnCancelListener(d -> appAfterEnable = null)
                    .show();
            return;
        }
        appDialog = new AlertDialog.Builder(this)
                .setTitle("Let Ledger read " + app)
                .setMessage("To read a balance from an app, turn on Ledger balance reader in Android's Accessibility settings. You do this once.\n\n"
                        + "Android will warn that it can see your screen. Ledger only looks at the one app it just opened from an account's link, only until it finds the balance, and keeps only the amount. Nothing is sent anywhere.\n\n"
                        + "1. Tap Open settings.\n"
                        + "2. Tap Installed apps (or Downloaded apps), then Ledger balance reader, and turn it on.\n"
                        + "3. If it's greyed out or says restricted: come back, tap App info, tap \u22EE at the top right, then Allow restricted settings. Then do step 2 again.\n\n"
                        + "When it's on, come back to Ledger and the update starts.")
                .setPositiveButton("Open settings", (d, w) -> {
                    try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); } catch (Exception ignored) {}
                })
                .setNeutralButton("App info", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {}
                })
                .setNegativeButton("Cancel", (d, w) -> appAfterEnable = null)
                .setOnCancelListener(d -> appAfterEnable = null)
                .show();
    }

    /** Ledger is in front again: hand over what the reader found, or notice it came back early. */
    private void checkAppRead() {
        AppReadService.Result r = AppReadService.take();
        if (r == null) {
            AppReadService.Pending p = AppReadService.pendingNow();
            if (p != null) {
                if (SystemClock.elapsedRealtime() - p.at < 3000) return;
                AppReadService.cancel();
                AppReadService.Result f = appFail(p.key, AppReadService.running()
                        ? "You came back to Ledger before the balance was read."
                        : "Ledger balance reader isn't running. In Accessibility settings, turn it off and on again, then tap Update now.");
                f.stopped = true;
                appDeliver(f);
                return;
            }
            String[] after = appAfterEnable;
            if (after != null && !(appDialog != null && appDialog.isShowing()) && SystemClock.elapsedRealtime() - appAfterAt > 1500) {
                if (SystemClock.elapsedRealtime() - appAfterAt > 10 * 60 * 1000) { appAfterEnable = null; return; }
                if (AppReadService.enabled(this)) { appAfterEnable = null; appStart(after[0], after[1], after[2], true); }
                else appExplain("", true);
            }
            return;
        }
        if (r.confirm) { appAskPick(r); return; }
        if (r.ok) { appConfirm(r); return; }
        appDeliver(r);
    }

    /** Read from the saved spot: nothing is saved until you say it's right. */
    private void appConfirm(final AppReadService.Result r) {
        final boolean canPick = r.cands != null && !r.cands.isEmpty();
        final List<String> rows = new ArrayList<>();
        rows.add("✓  Use " + money(r.amount));
        if (canPick) rows.add("✗  Wrong: let me pick the right one");
        rows.add("↻  Wrong: open " + r.appLabel + " and read again");
        rows.add("Skip");
        final boolean[] done = {false};
        appDialog = new AlertDialog.Builder(this)
                .setTitle(r.name + ": " + money(r.amount) + "?")
                .setItems(rows.toArray(new String[0]), (d, w) -> {
                    done[0] = true;
                    String row = rows.get(w);
                    if (w == 0) appDeliver(r);
                    else if (row.startsWith("✗")) { r.ok = false; r.confirm = true; appAskPick(r); }
                    else if (row.startsWith("↻")) appStart(r.key, r.url, r.name, true, true);
                    else appDeliver(appFail(r.key, "Skipped"));
                })
                .setOnDismissListener(d -> { if (!done[0]) appDeliver(appFail(r.key, "Skipped")); })
                .show();
    }

    private static String money(String plain) {
        double v;
        try { v = Double.parseDouble(plain); } catch (Exception e) { return plain; }
        return (v < 0 ? "-$" : "$") + String.format(Locale.US, "%,.2f", Math.abs(v));
    }

    /** First read of an app (or its saved spot changed): you pick which amount is the balance. */
    private void appAskPick(final AppReadService.Result r) {
        final List<AppReadService.Cand> c = r.cands;
        String[] rows = new String[c.size() + 1];
        for (int i = 0; i < c.size(); i++)
            rows[i] = c.get(i).amount + (c.get(i).label.isEmpty() ? "" : "   " + c.get(i).label);
        rows[c.size()] = "None of these";
        final boolean[] done = {false};
        new AlertDialog.Builder(this)
                .setTitle("Which is the balance for " + r.name + "?")
                .setItems(rows, (d, w) -> {
                    done[0] = true;
                    if (w >= c.size()) { appRetryAsk(r); return; }
                    final AppReadService.Cand pick = c.get(w);
                    AppReadService.edit(this, r.key, a -> a.put("pickId", pick.id).put("pickLabel", pick.label).put("pickRank", pick.rank));
                    r.ok = true;
                    r.confirm = false;
                    r.amount = AppReadService.plain(pick.value);
                    appDeliver(r);
                })
                .setNeutralButton("Try again", (d, w) -> {
                    done[0] = true;
                    appStart(r.key, r.url, r.name, true, true);
                })
                .setOnDismissListener(d -> {
                    if (!done[0]) appDeliver(appFail(r.key, "Not saved: no amount was picked."));
                })
                .show();
    }

    /** None of the amounts was the balance: most likely the app hadn't finished loading. */
    private void appRetryAsk(final AppReadService.Result r) {
        final boolean[] done = {false};
        new AlertDialog.Builder(this)
                .setTitle("Try again?")
                .setMessage("The balance may not have loaded yet. Ledger opens " + r.appLabel
                        + " again and waits longer before reading it. If it asks, unlock it or open the screen that shows the balance.")
                .setPositiveButton("Try again", (d, w) -> {
                    done[0] = true;
                    appStart(r.key, r.url, r.name, true, true);
                })
                .setNegativeButton("Cancel", (d, w) -> {})
                .setOnDismissListener(d -> {
                    if (!done[0]) appDeliver(appFail(r.key, "Not saved. Open " + r.appLabel + " to where the balance shows, then tap Update now."));
                })
                .show();
    }

    private static AppReadService.Result appFail(String key, String msg) {
        AppReadService.Result r = new AppReadService.Result();
        r.key = key;
        r.msg = msg;
        return r;
    }

    private void appDeliver(final AppReadService.Result r) {
        AppReadService.edit(this, r.key, a -> {
            a.put("lastAt", System.currentTimeMillis()).put("lastOk", r.ok).put("lastMsg", r.ok ? "" : r.msg);
            if (r.ok) a.put("on", true);
            if (r.ok && r.steps != null) a.put("steps", new JSONArray(r.steps));
        });
        String json;
        try {
            JSONObject o = new JSONObject().put("key", r.key).put("ok", r.ok);
            if (r.ok) o.put("amount", r.amount); else o.put("msg", r.msg);
            if (r.stopped) o.put("stopped", true);
            json = new JSONObject().put("mode", "app").put("results", new JSONArray().put(o)).toString();
        } catch (Exception e) { return; }
        if (pageReady) bankReply(json); else pendingBankResult = json;
    }

    // ---------- helpers ----------
    private void aiReply(boolean ok, String text) {
        js("window.ledgerAIResult&&window.ledgerAIResult(" + ok + "," + JSONObject.quote(text) + ")");
    }

    private void bankReply(String json) {
        String safe = json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        js("window.ledgerBankResult&&window.ledgerBankResult(" + safe + ")");
    }

    private void js(final String code) {
        runOnUiThread(() -> { if (wv != null) wv.evaluateJavascript(code, null); });
    }

    private void scanReply(String json) {
        // U+2028/2029 are legal in JSON but can break older JS parsers
        String safe = json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        js("window.ledgerScanResult&&window.ledgerScanResult(" + safe + ")");
    }

    private static String errJson(String msg) {
        try { return new JSONObject().put("error", msg).toString(); }
        catch (Exception e) { return "{\"error\":\"scan failed\"}"; }
    }

    // ---------- scanning (ML Kit, on the phone, nothing uploaded) ----------
    private void startScan(String source) {
        if ("camera".equals(source)) { startDocScanner(); return; }
        startScanPlain(source);
    }

    /** ML Kit's document scanner finds the page edges, crops and flattens it. It needs Google Play
     *  services and enough memory; if it can't run, fall back to the plain camera. */
    private void startDocScanner() {
        try {
            GmsDocumentScannerOptions o = new GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(false)
                    .setPageLimit(scanKeep ? 1 : PDF_MAX_PAGES)
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                    .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                    .build();
            GmsDocumentScanner sc = GmsDocumentScanning.getClient(o);
            sc.getStartScanIntent(this)
                    .addOnSuccessListener(sender -> {
                        try { startIntentSenderForResult(sender, SCAN_DOC_REQ, null, 0, 0, 0); }
                        catch (Exception e) { startScanPlain("camera"); }
                    })
                    .addOnFailureListener(e -> startScanPlain("camera"));
        } catch (Throwable t) {
            startScanPlain("camera");
        }
    }

    private void startScanPlain(String source) {
        try {
            if ("camera".equals(source)) {
                File dir = new File(getCacheDir(), "scan");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("no space for the photo");
                File f = new File(dir, "scan-" + System.currentTimeMillis() + ".jpg");
                cameraPath = f.getAbsolutePath();
                Uri out = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
                Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                i.putExtra(MediaStore.EXTRA_OUTPUT, out);
                i.setClipData(ClipData.newRawUri("scan", out));
                i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(i, SCAN_CAMERA_REQ);
            } else {
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/pdf"});
                startActivityForResult(Intent.createChooser(i, "Choose a photo or PDF"), SCAN_FILE_REQ);
            }
        } catch (ActivityNotFoundException e) {
            cameraPath = null;
            scanReply(errJson("no camera app found"));
        } catch (Exception e) {
            cameraPath = null;
            scanReply(errJson(String.valueOf(e.getMessage())));
        }
    }

    /** Runs on the io thread. Reads the images or the first pages of a PDF, sends lines to JS.
     *  For a receipt (keep), the first page is also saved as a compressed JPEG + thumbnail. */
    private void runScan(List<Uri> uris, boolean pdf, List<File> deleteAfter, boolean keep) {
        TextRecognizer rec = null;
        File pdfCopy = null;
        String photo = null;
        scanPages.clear();
        try {
            List<Bitmap> pages = new ArrayList<>();
            Uri uri = uris.get(0);
            if (pdf) {
                pdfCopy = new File(getCacheDir(), "scan-" + System.currentTimeMillis() + ".pdf");
                copy(uri, pdfCopy); // PdfRenderer needs a seekable file
                try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(pdfCopy, ParcelFileDescriptor.MODE_READ_ONLY);
                     PdfRenderer r = new PdfRenderer(pfd)) {
                    int n = Math.min(PDF_MAX_PAGES, r.getPageCount());
                    for (int p = 0; p < n; p++) {
                        try (PdfRenderer.Page page = r.openPage(p)) {
                            float scale = 2000f / Math.max(1, page.getWidth());
                            int w = Math.round(page.getWidth() * scale), h = Math.round(page.getHeight() * scale);
                            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                            new Canvas(b).drawColor(Color.WHITE);
                            page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                            pages.add(b);
                        }
                    }
                }
            } else {
                for (int k = 0; k < uris.size() && k < PDF_MAX_PAGES; k++) {
                    Bitmap b = decodeImage(uris.get(k));
                    if (b == null) throw new Exception("couldn't open that image");
                    pages.add(b);
                }
            }
            if (pages.isEmpty()) throw new Exception("nothing to read");
            if (keep) photo = keepReceiptPhoto(pages.get(0));

            rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
            JSONArray lines = new JSONArray(), shown = new JSONArray();
            int yOffset = 0, pg = 0;
            for (Bitmap b : pages) {
                Text text = Tasks.await(rec.process(InputImage.fromBitmap(b, 0)));
                int turned = 0; // the turn that the text in use was read at
                // A photo that came out sideways or upside down (the phone guessed the wrong way up):
                // read it again turned upright, which reads tables more reliably.
                int turn = uprightTurn(text);
                if (turn != 0) {
                    try {
                        Text again = Tasks.await(rec.process(InputImage.fromBitmap(b, turn)));
                        if (textLength(again) >= textLength(text) * 0.8) { text = again; turned = turn; }
                    } catch (Exception ignored) {}
                } else if (textLength(text) < 40) {
                    // next to nothing read: the text may be sideways and missed, so try both quarter turns
                    for (int q : new int[]{90, 270}) {
                        try {
                            Text again = Tasks.await(rec.process(InputImage.fromBitmap(b, q)));
                            if (textLength(again) > textLength(text)) { text = again; turned = q; }
                        } catch (Exception ignored) {}
                    }
                }
                for (Text.TextBlock block : text.getTextBlocks()) {
                    for (Text.Line line : block.getLines()) {
                        Rect r = line.getBoundingBox();
                        if (r == null) continue;
                        JSONObject o = new JSONObject()
                                .put("t", line.getText())
                                .put("x0", r.left).put("y0", r.top + yOffset)
                                .put("x1", r.right).put("y1", r.bottom + yOffset)
                                .put("pg", pg);
                        // corner points in reading order (page coordinates), so the app can square up tilted text
                        Point[] cp = line.getCornerPoints();
                        if (cp != null && cp.length == 4) {
                            JSONArray pts = new JSONArray();
                            for (Point q : cp) pts.put(q.x).put(q.y);
                            o.put("pts", pts);
                            JSONArray f = wordSpans(line, cp);
                            if (f != null) o.put("f", f);
                        }
                        lines.put(o);
                    }
                }
                if (!keep) shown.put(keepScanPage(b, turned));
                yOffset += Math.max(b.getWidth(), b.getHeight()) + 200; // keep pages apart so rows never merge
                pg++;
                b.recycle();
            }
            JSONObject out = new JSONObject().put("lines", lines);
            if (photo != null) out.put("photo", photo);
            if (!keep) out.put("pages", shown);
            scanReply(out.toString());
        } catch (Throwable e) {
            if (photo != null) deleteReceiptFiles(photo);
            String m = e.getMessage();
            if (e instanceof OutOfMemoryError) m = "the image is too large";
            scanReply(errJson(m == null ? "scan failed" : m));
        } finally {
            if (rec != null) rec.close();
            if (pdfCopy != null) pdfCopy.delete();
            if (deleteAfter != null) for (File f : deleteAfter) f.delete(); // the camera's original isn't kept
        }
    }

    /** Where each word starts and ends along its line, as fractions of the line (start, end, start, end, ...).
     *  Letters aren't all one width, so guessing this from letter counts puts figures in the wrong column. */
    private static JSONArray wordSpans(Text.Line line, Point[] lp) {
        try {
            double dx = lp[1].x - lp[0].x, dy = lp[1].y - lp[0].y, len2 = dx * dx + dy * dy;
            if (len2 <= 0) return null;
            JSONArray f = new JSONArray();
            for (Text.Element el : line.getElements()) {
                Point[] p = el.getCornerPoints();
                if (p == null || p.length < 2) return null;
                for (int k = 0; k < 2; k++) {
                    double at = ((p[k].x - lp[0].x) * dx + (p[k].y - lp[0].y) * dy) / len2;
                    f.put(Math.round(at * 10000) / 10000.0);
                }
            }
            return f.length() == 0 ? null : f;
        } catch (Exception e) {
            return null; // the page then estimates it, as before
        }
    }

    /** Keeps a scanned paystub page in memory for the teaching screen, turned the way its text was read.
     *  Returns its size in the same pixels as the text boxes, or an empty object if it couldn't be kept. */
    private JSONObject keepScanPage(Bitmap b, int turn) {
        byte[] jpg = new byte[0];
        JSONObject size = new JSONObject();
        Bitmap x = null;
        try {
            boolean side = turn == 90 || turn == 270;
            int w = side ? b.getHeight() : b.getWidth(), h = side ? b.getWidth() : b.getHeight();
            Matrix m = new Matrix();
            float s = Math.min(1f, 1800f / Math.max(w, h));
            m.postScale(s, s);
            if (turn != 0) m.postRotate(turn);
            x = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (x.compress(Bitmap.CompressFormat.JPEG, 72, bo)) {
                jpg = bo.toByteArray();
                size.put("w", w).put("h", h);
            }
        } catch (Throwable e) {
            jpg = new byte[0]; // no photo behind the fields, the words are drawn instead
            size = new JSONObject();
        } finally {
            if (x != null && x != b) x.recycle();
        }
        scanPages.add(jpg);
        return size;
    }

    private static int textLength(Text t) {
        int n = 0;
        for (Text.TextBlock bl : t.getTextBlocks()) n += bl.getText().replaceAll("\\s", "").length();
        return n;
    }

    /** Which way to turn the image (0, 90, 180 or 270, as InputImage rotation) so its text reads
     *  left to right, from the direction of the recognised lines weighted by their length. */
    private static int uprightTurn(Text t) {
        double sx = 0, sy = 0;
        for (Text.TextBlock bl : t.getTextBlocks()) {
            for (Text.Line ln : bl.getLines()) {
                Point[] p = ln.getCornerPoints();
                if (p == null || p.length < 2) continue;
                double dx = p[1].x - p[0].x, dy = p[1].y - p[0].y, len = Math.hypot(dx, dy);
                if (len <= 0) continue;
                int w = ln.getText().length();
                sx += dx / len * w;
                sy += dy / len * w;
            }
        }
        if (sx == 0 && sy == 0) return 0;
        double deg = Math.toDegrees(Math.atan2(sy, sx)); // 0 = upright, 90 = text runs down the image
        if (deg > 45 && deg <= 135) return 270;
        if (deg < -45 && deg >= -135) return 90;
        if (Math.abs(deg) > 135) return 180;
        return 0;
    }

    // ---------- receipt photos ----------
    private File receiptDir(boolean trash) {
        File d = new File(getFilesDir(), RECEIPT_DIR);
        if (trash) d = new File(d, "trash");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String thumbName(String name) { return name.substring(0, name.length() - 4) + ".t.jpg"; }

    /** The saved file for a receipt photo (or its thumbnail), looking in the trash too; null for a bad name. */
    private File receiptFile(String name, boolean thumb) {
        if (name == null || !RECEIPT_NAME.matcher(name).matches()) return null;
        String n = thumb ? thumbName(name) : name;
        File f = new File(receiptDir(false), n);
        if (f.exists()) return f;
        File t = new File(receiptDir(true), n);
        return t.exists() ? t : f;
    }

    private String keepReceiptPhoto(Bitmap b) {
        String name = "rc-" + System.currentTimeMillis() + ".jpg";
        try {
            File dir = receiptDir(false);
            writeJpeg(b, RECEIPT_EDGE, 72, new File(dir, name));
            writeJpeg(b, THUMB_EDGE, 70, new File(dir, thumbName(name)));
            return name;
        } catch (Throwable t) {
            deleteReceiptFiles(name);
            return null; // the scan still works, just without a photo
        }
    }

    private static void writeJpeg(Bitmap b, int edge, int quality, File f) throws Exception {
        float s = Math.min(1f, (float) edge / Math.max(b.getWidth(), b.getHeight()));
        Bitmap x = s < 1f ? Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * s)),
                Math.max(1, Math.round(b.getHeight() * s)), true) : b;
        try (OutputStream os = new FileOutputStream(f)) {
            if (!x.compress(Bitmap.CompressFormat.JPEG, quality, os)) throw new Exception("couldn't save the photo");
        } finally {
            if (x != b) x.recycle();
        }
    }

    private void deleteReceiptFiles(String name) {
        if (name == null || !RECEIPT_NAME.matcher(name).matches()) return;
        for (boolean trash : new boolean[]{false, true}) {
            new File(receiptDir(trash), name).delete();
            new File(receiptDir(trash), thumbName(name)).delete();
        }
    }

    private static boolean moveFile(File from, File to) {
        if (!from.exists()) return false;
        if (from.renameTo(to)) { to.setLastModified(System.currentTimeMillis()); return true; }
        return false;
    }

    /** Photos no receipt points to (and older than a day, so a scan in progress is safe) go to
     *  the trash; trashed photos a receipt points to again (Undo, a restore) come back; the trash
     *  is emptied after 30 days. */
    private void pruneReceipts(Set<String> keep) {
        long now = System.currentTimeMillis();
        File live = receiptDir(false), trash = receiptDir(true);
        File[] fs = live.listFiles();
        if (fs != null) for (File f : fs) {
            String n = f.getName();
            if (!f.isFile() || !RECEIPT_NAME.matcher(n).matches() || keep.contains(n)) continue;
            if (now - f.lastModified() < DAY_MS) continue;
            moveFile(f, new File(trash, n));
            moveFile(new File(live, thumbName(n)), new File(trash, thumbName(n)));
        }
        File[] ts = trash.listFiles();
        if (ts != null) for (File f : ts) {
            String n = f.getName();
            if (!f.isFile()) continue;
            String main = n.endsWith(".t.jpg") ? n.substring(0, n.length() - 6) + ".jpg" : n;
            if (keep.contains(main)) moveFile(f, new File(live, n));
            else if (now - f.lastModified() > 30 * DAY_MS) f.delete();
        }
        // orphan thumbnails
        File[] left = live.listFiles();
        if (left != null) for (File f : left) {
            String n = f.getName();
            if (n.endsWith(".t.jpg") && !new File(live, n.substring(0, n.length() - 6) + ".jpg").exists()
                    && now - f.lastModified() > DAY_MS) f.delete();
        }
    }

    private void receiptExportStatus(String msg) {
        js("window.ledgerReceiptExport&&window.ledgerReceiptExport(" + JSONObject.quote(msg) + ")");
    }

    private static String csvCell(Object v) {
        String t = v == null || v == JSONObject.NULL ? "" : String.valueOf(v);
        if (t.startsWith("=") || t.startsWith("+") || t.startsWith("-") || t.startsWith("@")) t = "'" + t; // no formulas in Sheets/Excel
        return "\"" + t.replace("\"", "\"\"") + "\"";
    }

    /** receipts.json + receipts.csv + photos/, in one zip at the place the user picked. */
    private void writeReceiptZip(Uri uri, String json) {
        int photos = 0, missing = 0;
        try (OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
            if (os == null) throw new Exception("couldn't open the file");
            JSONArray arr = new JSONArray(json);
            try (ZipOutputStream z = new ZipOutputStream(os)) {
                z.putNextEntry(new ZipEntry("receipts.json"));
                z.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
                StringBuilder csv = new StringBuilder("date,merchant,total,tax,refund,card,category,photo\n");
                byte[] buf = new byte[64 * 1024];
                Set<String> done = new HashSet<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    String ph = r.optString("photo", "");
                    File f = ph.isEmpty() ? null : receiptFile(ph, false);
                    boolean has = f != null && f.exists();
                    csv.append(csvCell(r.opt("date"))).append(',').append(csvCell(r.opt("merchant"))).append(',')
                       .append(csvCell(r.opt("total"))).append(',').append(csvCell(r.opt("tax"))).append(',')
                       .append(r.optBoolean("refund") ? "yes" : "").append(',').append(csvCell(r.opt("card"))).append(',')
                       .append(csvCell(r.opt("catName"))).append(',').append(has ? csvCell("photos/" + ph) : "\"\"").append('\n');
                    if (ph.isEmpty()) continue;
                    if (!has) { missing++; continue; }
                    if (!done.add(ph)) continue;
                    z.putNextEntry(new ZipEntry("photos/" + ph));
                    try (InputStream in = new java.io.FileInputStream(f)) {
                        int n;
                        while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
                    }
                    z.closeEntry();
                    photos++;
                }
                z.putNextEntry(new ZipEntry("receipts.csv"));
                z.write(csv.toString().getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
            receiptExportStatus("✓ Saved " + arr.length() + " receipt" + (arr.length() == 1 ? "" : "s") + " with "
                    + photos + " photo" + (photos == 1 ? "" : "s") + (missing > 0 ? " (" + missing + " photo" + (missing == 1 ? " wasn't" : "s weren't") + " on this phone)" : "") + ".");
        } catch (Throwable e) {
            receiptExportStatus("✗ Couldn't save the export: " + e.getMessage());
        }
    }

    private void copy(Uri from, File to) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(from);
             OutputStream out = new FileOutputStream(to)) {
            if (in == null) throw new Exception("couldn't open the file");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    /** Decodes a photo at a sensible size and turns it upright using its EXIF orientation. */
    private Bitmap decodeImage(Uri uri) throws Exception {
        ContentResolver cr = getContentResolver();
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = cr.openInputStream(uri)) { BitmapFactory.decodeStream(in, null, bounds); }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SCAN_MAX_EDGE) sample *= 2;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b;
        try (InputStream in = cr.openInputStream(uri)) { b = BitmapFactory.decodeStream(in, null, o); }
        if (b == null) return null;

        int rotate = 0;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in != null) {
                int or = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (or == ExifInterface.ORIENTATION_ROTATE_90) rotate = 90;
                else if (or == ExifInterface.ORIENTATION_ROTATE_180) rotate = 180;
                else if (or == ExifInterface.ORIENTATION_ROTATE_270) rotate = 270;
            }
        } catch (Exception ignored) {}

        float scale = Math.min(1f, (float) SCAN_MAX_EDGE / Math.max(b.getWidth(), b.getHeight()));
        if (rotate != 0 || scale < 1f) {
            Matrix m = new Matrix();
            m.postScale(scale, scale);
            m.postRotate(rotate);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (r != b) b.recycle();
            b = r;
        }
        return b;
    }

    // ---------- budget snapshot (Markdown + JSON, e.g. in a Google Drive folder) ----------
    // Uses Android's own file picker (Storage Access Framework). Google Drive shows up there,
    // so no Google sign-in or API keys are needed: Max picks the two files once, the app keeps
    // permission to them, and every save overwrites both in place.
    private android.content.SharedPreferences snapPrefs() {
        return getSharedPreferences("ledger", Context.MODE_PRIVATE);
    }

    private Uri snapUri(String key) {
        String u = snapPrefs().getString(key, null);
        return u == null ? null : Uri.parse(u);
    }

    private void snapPick(int req, String mime, String name) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(mime);
        i.putExtra(Intent.EXTRA_TITLE, name);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, req);
        } catch (Exception e) {
            if (pendingSnapMd != null) { dropAccess(pendingSnapMd); pendingSnapMd = null; }
            snapStatus(false, "No file picker available on this phone.");
        }
    }

    /** Keeps write access after the app restarts. Drive and local storage both allow it. */
    private void keepAccess(Uri uri, int flags) {
        try {
            int f = flags & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (f == 0) f = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            getContentResolver().takePersistableUriPermission(uri, f);
        } catch (Exception ignored) {
            // provider doesn't offer lasting access; writes still work until the app closes
        }
    }

    private void dropAccess(Uri uri) {
        try {
            getContentResolver().releasePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {}
    }

    private String displayName(Uri uri, String fallback) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception ignored) {}
        return fallback;
    }

    /** Replaces the whole file. "wt" truncates; never plain "w", which can leave old text at the end. */
    private void overwrite(Uri uri, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        OutputStream os;
        try {
            os = getContentResolver().openOutputStream(uri, "wt");
        } catch (IllegalArgumentException | java.io.FileNotFoundException modeRefused) {
            os = getContentResolver().openOutputStream(uri, "rwt");
        }
        if (os == null) throw new Exception("couldn't open the file");
        try (OutputStream o = os) { o.write(bytes); }
    }

    /**
     * Why the snapshot files can't be reached: the app behind them (usually Google Drive) is
     * turned off, missing or not answering, or the files themselves are gone. Changes nothing,
     * so the saved location works again as soon as the app is back.
     */
    private SnapMessages.Holder snapHolder(Uri uri) {
        String authority = uri == null ? null : uri.getAuthority();
        if (authority == null) return SnapMessages.Holder.OK;
        PackageManager pm = getPackageManager();
        android.content.pm.ProviderInfo prov = null;
        try { prov = pm.resolveContentProvider(authority, 0); } catch (Exception ignored) {}
        if (prov == null) {
            // the files' app isn't answering; find out if it's turned off or gone
            String pkg = SnapMessages.isDrive(authority) ? SnapMessages.DRIVE_PACKAGE : null;
            if (pkg == null) {
                try {
                    android.content.pm.ProviderInfo off = pm.resolveContentProvider(authority,
                            PackageManager.MATCH_DISABLED_COMPONENTS);
                    if (off != null) pkg = off.packageName;
                } catch (Exception ignored) {}
            }
            if (pkg == null) return SnapMessages.Holder.MISSING;
            try {
                int st = pm.getApplicationEnabledSetting(pkg);   // throws if it isn't installed
                if (st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                        || st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                        || st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED)
                    return SnapMessages.Holder.OFF;
            } catch (IllegalArgumentException notInstalled) {
                return SnapMessages.Holder.MISSING;
            } catch (Exception ignored) {}
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS
                        | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS);
                if (!ai.enabled) return SnapMessages.Holder.OFF;
                if (Build.VERSION.SDK_INT >= 35 && ai.isArchived) return SnapMessages.Holder.MISSING;
                return SnapMessages.Holder.NOT_ANSWERING;
            } catch (PackageManager.NameNotFoundException e) {
                return SnapMessages.Holder.MISSING;
            } catch (Exception e) {
                return SnapMessages.Holder.NOT_ANSWERING;
            }
        }
        // the app answers: are the files still there?
        try (Cursor c = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c == null || !c.moveToFirst()) return SnapMessages.Holder.FILES_GONE;
        } catch (SecurityException e) {
            return SnapMessages.Holder.OK;
        } catch (Exception e) {
            return SnapMessages.Holder.FILES_GONE;
        }
        return SnapMessages.Holder.OK;
    }

    private void snapStatus(boolean ok, String msg) {
        js("window.ledgerSnapshotStatus&&window.ledgerSnapshotStatus(" + ok + "," + JSONObject.quote(msg) + ")");
    }

    // ---------- automatic backups in Documents/Ledger ----------
    private static boolean validBackupName(String name) {
        return name != null && name.matches("[A-Za-z0-9._ ()-]{1,100}\\.json");
    }

    private static final class BackupFile {
        final String name; final long size; final Uri uri; final File file;
        BackupFile(String n, long s, Uri u, File f) { name = n; size = s; uri = u; file = f; }
    }

    /** Backups this app wrote, newest first. */
    private List<BackupFile> listAutoBackups() {
        List<BackupFile> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            Uri col = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            String[] proj = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE};
            String sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND " + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
            String[] args = {Environment.DIRECTORY_DOCUMENTS + "/" + BACKUP_DIR + "%", "ledger-%.json"};
            try (Cursor c = getContentResolver().query(col, proj, sel, args, null)) {
                if (c != null) while (c.moveToNext()) {
                    long id = c.getLong(0);
                    out.add(new BackupFile(c.getString(1), c.getLong(2),
                            android.content.ContentUris.withAppendedId(col, id), null));
                }
            } catch (Exception ignored) {}
        } else {
            File dir = legacyDir();
            File[] fs = dir.listFiles();
            if (fs != null) for (File f : fs)
                if (f.getName().startsWith("ledger-") && f.getName().endsWith(".json"))
                    out.add(new BackupFile(f.getName(), f.length(), null, f));
        }
        // names start with ledger-auto-YYYY-MM-DD_HHMM, so name order is time order
        Collections.sort(out, (a, b) -> b.name.compareTo(a.name));
        return out;
    }

    private File legacyDir() {
        File d = new File(getExternalFilesDir(null), BACKUP_DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void writeAutoBackup(String name, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/" + BACKUP_DIR + "/");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
            if (uri == null) throw new Exception("couldn't create the file");
            try (OutputStream os = cr.openOutputStream(uri, "w")) {
                if (os == null) throw new Exception("couldn't open the file");
                os.write(bytes);
            } catch (Exception e) {
                cr.delete(uri, null, null);
                throw e;
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } else {
            try (OutputStream os = new FileOutputStream(new File(legacyDir(), name))) { os.write(bytes); }
        }
        // keep the newest few
        List<BackupFile> all = listAutoBackups();
        int closes = 0;
        for (int i = 0; i < all.size(); i++) {
            BackupFile f = all.get(i);
            // daily backups would push the month closes out within two weeks, so those are kept longer
            boolean close = f.name.contains("-month-close") && ++closes <= MONTH_CLOSES_KEPT;
            if (i < BACKUPS_KEPT || close) continue;
            try {
                if (f.uri != null) getContentResolver().delete(f.uri, null, null);
                else if (f.file != null) f.file.delete();
            } catch (Exception ignored) {}
        }
    }

    private String readAutoBackup(String name) throws Exception {
        for (BackupFile f : listAutoBackups()) {
            if (!f.name.equals(name)) continue;
            try (InputStream in = f.uri != null ? getContentResolver().openInputStream(f.uri)
                    : new java.io.FileInputStream(f.file)) {
                if (in == null) return "";
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                return new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    public static void scheduleDaily(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        Intent i = new Intent(ctx, AlarmReceiver.class);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 1001, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 9);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        if (cal.getTimeInMillis() <= System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1);
        am.setInexactRepeating(AlarmManager.RTC_WAKEUP,
                cal.getTimeInMillis(), AlarmManager.INTERVAL_DAY, pi);
    }

    /** Everything the HTML app can call as window.Android.* */
    public class Bridge {

        @JavascriptInterface
        public void notify(String title, String body) {
            Notify.post(MainActivity.this, title, body, (title + body).hashCode());
        }

        @JavascriptInterface
        public void setSchedule(String json) {
            getSharedPreferences("ledger", Context.MODE_PRIVATE)
                    .edit().putString("schedule", json).apply();
        }

        /** Open a web, mail or phone link. Bank/broker apps that claim their https links open directly. */
        @JavascriptInterface
        public void openUrl(String url) {
            try {
                Uri u = Uri.parse(url);
                String sch = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
                if (!(sch.equals("https") || sch.equals("http") || sch.equals("mailto") || sch.equals("tel"))) {
                    // an app-only link (not https): open it only in the installed app that claims it
                    LinkTarget t = linkTarget(url, false);
                    if (t.intent == null || t.pkg == null || !t.installed) return;
                    startActivity(new Intent(t.intent).setPackage(t.pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return;
                }
                Intent i = new Intent(Intent.ACTION_VIEW, u);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception ignored) {}
        }

        /** "Save to file": asks where to save, then writes the text there. */
        @JavascriptInterface
        public void saveBackup(final String name, final String text) {
            runOnUiThread(() -> {
                pendingSaveText = text;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_TITLE, name);
                try {
                    startActivityForResult(i, SAVE_REQ);
                } catch (Exception e) {
                    pendingSaveText = null;
                    js("window.ledgerBackupStatus&&window.ledgerBackupStatus(" + JSONObject.quote("✗ No file picker available") + ")");
                }
            });
        }

        /** Writes a backup to Documents/Ledger without asking, keeping the newest 14 and the last 6 month closes. */
        @JavascriptInterface
        public void autoBackup(final String name, final String text) {
            if (!validBackupName(name) || text == null) return;
            io.execute(() -> {
                try {
                    writeAutoBackup(name, text);
                    js("window.ledgerAutoBackupStatus&&window.ledgerAutoBackupStatus(true,'')");
                } catch (Exception e) {
                    js("window.ledgerAutoBackupStatus&&window.ledgerAutoBackupStatus(false," + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
                }
            });
        }

        /** JSON list of automatic backups, newest first: [{name,size}] */
        @JavascriptInterface
        public String listBackups() {
            JSONArray a = new JSONArray();
            try {
                for (BackupFile f : listAutoBackups())
                    a.put(new JSONObject().put("name", f.name).put("size", f.size));
            } catch (Exception ignored) {}
            return a.toString();
        }

        @JavascriptInterface
        public String readBackup(String name) {
            if (!validBackupName(name)) return "";
            try { return readAutoBackup(name); } catch (Exception e) { return ""; }
        }

        /** Budget snapshot: pick (or re-pick) the Markdown and JSON files, e.g. in a Drive folder. */
        @JavascriptInterface
        public void snapshotPick() {
            runOnUiThread(() -> snapPick(SNAP_MD_REQ, "text/markdown", "ledger-budget.md"));
        }

        /** {"on":bool,"md":name,"json":name} */
        @JavascriptInterface
        public String snapshotInfo() {
            try {
                android.content.SharedPreferences p = snapPrefs();
                boolean on = p.getString("snapMd", null) != null && p.getString("snapJson", null) != null;
                return new JSONObject().put("on", on)
                        .put("md", p.getString("snapMdName", "")).put("json", p.getString("snapJsonName", ""))
                        .toString();
            } catch (Exception e) { return "{\"on\":false}"; }
        }

        /** Overwrites both snapshot files. Answers via window.ledgerSnapshotStatus(ok, message). */
        @JavascriptInterface
        public void snapshotWrite(final String md, final String json) {
            final Uri mdUri = snapUri("snapMd"), jsonUri = snapUri("snapJson");
            if (mdUri == null || jsonUri == null || md == null || json == null) return;
            io.execute(() -> {
                try {
                    overwrite(mdUri, md);
                    overwrite(jsonUri, json);
                    snapStatus(true, "");
                } catch (SecurityException e) {
                    // a turned-off Drive can also surface this way, so check the app first
                    SnapMessages.Holder h = snapHolder(mdUri);
                    snapStatus(false, h == SnapMessages.Holder.OK || h == SnapMessages.Holder.FILES_GONE
                            ? SnapMessages.accessLost() : SnapMessages.saveFailed(mdUri.getAuthority(), h));
                } catch (Exception e) {
                    // plain words, never the raw "No content provider: content://..." text
                    snapStatus(false, SnapMessages.saveFailed(mdUri.getAuthority(), snapHolder(mdUri)));
                }
            });
        }

        /** Stops writing snapshots. The files already written stay where they are. */
        @JavascriptInterface
        public void snapshotOff() {
            Uri md = snapUri("snapMd"), json = snapUri("snapJson");
            if (md != null) dropAccess(md);
            if (json != null) dropAccess(json);
            snapPrefs().edit().remove("snapMd").remove("snapMdName")
                    .remove("snapJson").remove("snapJsonName").apply();
        }

        /** Scan a paystub or receipt: source is "camera" or "file". Answers via window.ledgerScanResult. */
        @JavascriptInterface
        public void scanDocument(final String source) {
            scanKeep = false;
            runOnUiThread(() -> startScan(source));
        }

        /** Same, saying what is scanned: a receipt keeps its photo (the answer then has "photo"). */
        @JavascriptInterface
        public void scanDocumentFor(final String source, final String kind) {
            scanKeep = "receipt".equals(kind);
            runOnUiThread(() -> startScan(source));
        }

        /** A page of the paystub just scanned, as a data: URL ("" if it's gone). Never written to storage. */
        @JavascriptInterface
        public String scanPage(final int i) {
            byte[] b;
            synchronized (scanPages) { b = i >= 0 && i < scanPages.size() ? scanPages.get(i) : null; }
            return b == null || b.length == 0 ? "" : "data:image/jpeg;base64," + Base64.encodeToString(b, Base64.NO_WRAP);
        }

        @JavascriptInterface
        public void scanPagesDrop() { scanPages.clear(); }

        /** A receipt photo as a data: URL ("" if it isn't on this phone). */
        @JavascriptInterface
        public String receiptPhoto(final String name, final boolean thumb) {
            File f = receiptFile(name, thumb);
            if (f != null && !f.exists() && thumb) f = receiptFile(name, false);
            if (f == null || !f.exists() || f.length() > 8L * 1024 * 1024) return "";
            try (InputStream in = new java.io.FileInputStream(f)) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream((int) f.length());
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                return "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        /** Drops the photo of a scan that wasn't saved. */
        @JavascriptInterface
        public void receiptDelete(final String name) {
            io.execute(() -> deleteReceiptFiles(name));
        }

        /** keepJson: every photo name a receipt still points to. */
        @JavascriptInterface
        public void receiptPrune(final String keepJson) {
            final Set<String> keep = new HashSet<>();
            try {
                JSONArray a = new JSONArray(keepJson);
                for (int i = 0; i < a.length(); i++) keep.add(a.optString(i, ""));
            } catch (Exception e) {
                return; // never prune on a list we couldn't read
            }
            io.execute(() -> { try { pruneReceipts(keep); } catch (Exception ignored) {} });
        }

        /** "Export with photos": asks where to save a zip of the receipt records and their photos. */
        @JavascriptInterface
        public void receiptPhotosExport(final String json) {
            runOnUiThread(() -> {
                pendingZipJson = json;
                Calendar c = Calendar.getInstance();
                String day = String.format(java.util.Locale.US, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/zip");
                i.putExtra(Intent.EXTRA_TITLE, "ledger-receipts-" + day + ".zip");
                try {
                    startActivityForResult(i, RECEIPT_ZIP_REQ);
                } catch (Exception e) {
                    pendingZipJson = null;
                    receiptExportStatus("✗ No file picker available");
                }
            });
        }

        // ---------- AI for Analyze: Claude or Hermes ----------
        // Keys go in once and are never handed back to the page: only whether one is set
        // and its last 4 characters.

        /** {"provider":"claude|hermes","claude":{set,tail,model},"hermes":{set,tail,url}} */
        @JavascriptInterface
        public String aiStatus() {
            try {
                AiKeyStore ks = new AiKeyStore(MainActivity.this);
                boolean c = ks.has(AiKeyStore.CLAUDE), h = ks.has(AiKeyStore.HERMES);
                return new JSONObject().put("provider", ks.provider())
                        .put("claude", new JSONObject().put("set", c).put("tail", c ? ks.tail(AiKeyStore.CLAUDE) : "")
                                .put("model", ks.claudeModel()))
                        .put("hermes", new JSONObject().put("set", h && !ks.hermesUrl().isEmpty())
                                .put("tail", h ? ks.tail(AiKeyStore.HERMES) : "").put("url", ks.hermesUrl()))
                        .toString();
            } catch (Exception e) { return "{\"provider\":\"claude\"}"; }
        }

        @JavascriptInterface
        public void aiSetProvider(String p) {
            new AiKeyStore(MainActivity.this).setProvider(p);
        }

        /** Picks the Claude model for Analyze (Haiku, Sonnet or Opus 5.5). */
        @JavascriptInterface
        public void aiSetModel(String m) {
            new AiKeyStore(MainActivity.this).setClaudeModel(m);
        }

        /** Saves the Claude key (encrypted, this phone only). False if it doesn't look like an Anthropic key. */
        @JavascriptInterface
        public boolean aiSetKey(String key) {
            return new AiKeyStore(MainActivity.this).set(key);
        }

        @JavascriptInterface
        public void aiClearKey() {
            new AiKeyStore(MainActivity.this).clear();
        }

        /** Saves the Hermes address and key (key blank = keep the saved one). Returns "" or what's wrong. */
        @JavascriptInterface
        public String aiSetHermes(String url, String key) {
            AiKeyStore ks = new AiKeyStore(MainActivity.this);
            String bad = HermesAdvisor.checkUrl(url);
            if (!bad.isEmpty()) return bad;
            boolean newKey = key != null && !key.trim().isEmpty();
            if (!newKey && !ks.has(AiKeyStore.HERMES)) return "Add the key you set as API_SERVER_KEY in Hermes.";
            if (newKey && key.trim().length() < 8) return "That key looks too short.";
            ks.setHermes(url.trim(), key);
            return "";
        }

        @JavascriptInterface
        public void aiClearHermes() {
            new AiKeyStore(MainActivity.this).clearHermes();
        }

        // ---------- Auto update balances ----------
        // Logins are typed into a box on the auto update screen, never into this page, and are
        // never handed back to it. The page only learns which accounts have it on.

        /** {"cash:123":{site,login,trained,lastAt,lastOk,lastMsg}} — no user names or passwords. */
        @JavascriptInterface
        public String bankStatus() {
            return new BankStore(MainActivity.this).status();
        }

        /** Turns auto update on: asks for the login, then opens the site to learn the balance. */
        @JavascriptInterface
        public void bankSetup(final String key, final String url, final String name) {
            bankOpen("setup", bankItems(key, url, name), true);
        }

        /** Updates every account in the list: [{key,url,name}]. */
        @JavascriptInterface
        public void bankRun(final String itemsJson) {
            bankOpen("run", itemsJson, false);
        }

        /** Opens one account's site to tap its balance again. */
        @JavascriptInterface
        public void bankTeach(final String key, final String url, final String name) {
            bankOpen("run", bankItems(key, url, name), true);
        }

        /** Turns auto update off and deletes the saved login (and that site's cookies). */
        @JavascriptInterface
        public void bankSetupItems(final String itemsJson) {
            bankOpen("setup", itemsJson, true);
        }

        @JavascriptInterface
        public void bankTeachItems(final String itemsJson) {
            bankOpen("run", itemsJson, true);
        }

        /** Text passcodes and saved security questions for one account. */
        @JavascriptInterface
        public void bankSettingsItems(final String itemsJson) {
            bankOpen("settings", itemsJson, false);
        }

        @JavascriptInterface
        public void bankForget(final String key) {
            bankOpen("forget", bankItems(key, "", ""), false);
        }

        /** {"kind":"app"|"site"|"none","label":"App name","installed":true} for an account's link. */
        @JavascriptInterface
        public String appLinkInfo(String url) {
            LinkTarget t = linkTarget(url, false);
            try {
                String kind = t.intent == null ? "none" : (t.pkg != null || !t.web) ? "app" : "site";
                return new JSONObject().put("kind", kind).put("label", t.label).put("installed", t.installed).toString();
            } catch (Exception e) { return "{}"; }
        }

        /** {"cash:123":{mode,on,picked,lastAt,lastOk,lastMsg},"_enabled":true} — no amounts. */
        @JavascriptInterface
        public String appStatus() {
            try {
                JSONObject all = AppReadService.load(MainActivity.this), out = new JSONObject();
                java.util.Iterator<String> it = all.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    JSONObject a = all.optJSONObject(k);
                    if (a == null) continue;
                    out.put(k, new JSONObject().put("mode", a.optString("mode", "")).put("on", a.optBoolean("on", false))
                            .put("picked", a.has("pickRank")).put("lastAt", a.optLong("lastAt", 0))
                            .put("lastOk", a.optBoolean("lastOk", false)).put("lastMsg", a.optString("lastMsg", "")));
                }
                out.put("_enabled", AppReadService.enabled(MainActivity.this));
                return out.toString();
            } catch (Exception e) { return "{}"; }
        }

        /** App or Website for one account: "app", "site", or "auto" to let Ledger pick. */
        @JavascriptInterface
        public void appSetMode(final String key, final String mode) {
            AppReadService.edit(MainActivity.this, key, a -> {
                if ("app".equals(mode) || "site".equals(mode)) a.put("mode", mode); else a.remove("mode");
            });
        }

        @JavascriptInterface
        public void appTurnOn(final String key, final String url, final String name) {
            AppReadService.edit(MainActivity.this, key, a -> a.put("on", true));
            runOnUiThread(() -> appStart(key, url, name));
        }

        @JavascriptInterface
        public void appRun(final String key, final String url, final String name) {
            runOnUiThread(() -> appStart(key, url, name));
        }

        /** Forget which amount is the balance, then read the app again and pick it. */
        @JavascriptInterface
        public void appTeach(final String key, final String url, final String name) {
            AppReadService.edit(MainActivity.this, key, a -> { a.remove("pickId"); a.remove("pickLabel"); a.remove("pickRank"); a.remove("steps"); });
            runOnUiThread(() -> appStart(key, url, name));
        }

        @JavascriptInterface
        public void appTurnOff(final String key) {
            AppReadService.edit(MainActivity.this, key, a -> {
                String m = a.optString("mode", "");
                java.util.Iterator<String> it = a.keys();
                List<String> ks = new ArrayList<>();
                while (it.hasNext()) ks.add(it.next());
                for (String k : ks) a.remove(k);
                if (!m.isEmpty()) a.put("mode", m);
            });
        }

        /** Sends the budget summary to the chosen AI. Answers via window.ledgerAIResult(ok, text). */
        @JavascriptInterface
        public void askAI(final String budgetJson) {
            if (aiBusy) return;
            final AiKeyStore ks = new AiKeyStore(MainActivity.this);
            final boolean hermes = "hermes".equals(ks.provider());
            final String key = ks.getSecret(hermes ? AiKeyStore.HERMES : AiKeyStore.CLAUDE);
            final String url = ks.hermesUrl();
            final String model = ks.claudeModel();
            if (key == null || (hermes && url.isEmpty())) {
                aiReply(false, hermes ? "Hermes isn't set up yet." : "No Claude API key saved yet.");
                return;
            }
            aiBusy = true;
            final String json = budgetJson == null ? "{}" : budgetJson;
            aiExec.execute(() -> {
                try {
                    ClaudeAdvisor.Result r = hermes ? HermesAdvisor.ask(url, key, json) : ClaudeAdvisor.ask(key, json, model);
                    aiReply(r.ok, r.text);
                } finally {
                    aiBusy = false;
                }
            });
        }
    }
}
