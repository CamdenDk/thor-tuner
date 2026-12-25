package dev.claude.thortuner;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;

// Thor Tuner control panel: the UI is assets/index.html; it drives the module's tt.sh through root.
// Two ways to get root, chosen at startup:
//   - Magisk present: "su -c" (as before), module at /data/adb/modules/thor_tuner.
//   - No Magisk: AYN's own root service pservice/PServerBinder (the one behind Thor settings "Run script as
//     Root"), which answers any app. On first launch the app installs the module to /data/thor_tuner through it.
public class MainActivity extends Activity {
    WebView web;
    // resolved once by initRoot(): "sh <moduleDir>/tt.sh " . The page's bridge waits on this latch before running.
    volatile String ttCmd, modDir = "/data/adb/modules/thor_tuner";
    final CountDownLatch ready = new CountDownLatch(1);
    volatile boolean usePserver;     // true = send commands to PServerBinder; false = su -c
    volatile Object pserver;         // cached IBinder
    File filesDir;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        try { filesDir = (File) getClass().getMethod("getFilesDir").invoke(this); } catch (Exception e) { }
        // v5.6 crash logs: an app crash is kept in its own folder and handed to the module (crash.log) at the next start
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, e) -> {
            try (FileOutputStream o = new FileOutputStream(new File(filesDir, "crash.txt"), true)) { java.io.StringWriter w = new java.io.StringWriter(); e.printStackTrace(new java.io.PrintWriter(w)); o.write(("app crash in thread " + th.getName() + "\n" + w + "\n").getBytes("UTF-8")); } catch (Throwable t) { }
            if (prev != null) prev.uncaughtException(th, e); });
        web = page(""); setContentView(web);
        new Thread(this::initRoot, "init-root").start();
    }

    // one WebView with the bundled page. Only that page may run: it has a root bridge, so never navigate anywhere else.
    WebView page(String hash) {
        WebView v = new WebView(this); v.setBackgroundColor(0xFF000000);
        WebSettings s = v.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true);
        v.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView w, String url) { return true; }
            @Override public boolean onRenderProcessGone(WebView w, android.webkit.RenderProcessGoneDetail d) { pageGone(w); return true; } // not handled = Android closes the whole app
        });
        v.addJavascriptInterface(new Bridge(v), "Root"); v.loadUrl("file:///android_asset/index.html" + hash); return v;
    }
    // Android ended the page's process (memory needed by a game, or it crashed): a fresh page, opened where it was. 3 times in a minute = give up
    static void immersive(WebView v) { v.setSystemUiVisibility(0x1000 | 0x4 | 0x2 | 0x400 | 0x200 | 0x100); } // fullscreen, no bars
    volatile String at = "dash"; volatile boolean shown; long goneAt; int goneN;
    void pageGone(WebView v) {
        if (v == bweb) { hideBottom(); if (shown) showBottom(); return; }
        if (v != web) { destroyWeb(v); return; }
        long now = System.currentTimeMillis(); goneN = now - goneAt < 60000 ? goneN + 1 : 1; if (goneN == 1) goneAt = now;
        web = null; if (goneN > 3) { destroyWeb(v); finish(); return; }
        web = page("#p=" + at); setContentView(web); immersive(web); destroyWeb(v); dual(pres != null);
    }
    // every call into a page from another thread: the page may be gone by then (the app was closed while root was still answering)
    static void js(final WebView v, final String s) { if (v != null) v.post(() -> { try { v.evaluateJavascript(s, null); } catch (Throwable t) { } }); }
    void ui(Runnable r) { WebView v = web; if (v != null) v.post(r); }
    // Back (gesture, or B on the pad): closes what is open over the page, then goes Home, then leaves the app
    boolean backAsked;
    @Override public void onBackPressed() {
        final WebView v = web; if (v == null || backAsked) { leave(); return; } // a second Back while the first got no answer: leave
        backAsked = true; v.evaluateJavascript("window.goBack?goBack():0", r -> { backAsked = false; if (!"1".equals(r)) leave(); });
    }
    void leave() { backAsked = false; super.onBackPressed(); }

    // Pick the root channel, find (or install) the module, then release the bridge.
    void initRoot() {
        try {
            exemptHiddenApi();                                  // let a normal app reflect ServiceManager/Parcel (Android 13)
            usePserver = !probeSu() && bindPserver();           // Magisk -> su; else pservice
            String mod = rootExec("for m in /data/adb/modules/thor_tuner /data/thor_tuner; do [ -f $m/tt.sh ] && { echo $m; break; }; done", null).trim();
            if (usePserver && (mod.isEmpty() || mod.equals("/data/thor_tuner") && bundledVer() > installedVer())) {
                String m = selfInstall();   // no Magisk: first install, or this APK carries a newer module than /data/thor_tuner
                if (!m.isEmpty() || mod.isEmpty()) mod = m;
            }
            if (mod.isEmpty()) mod = "/data/adb/modules/thor_tuner"; // Magisk flash not finished; let tt.sh errors show
            modDir = mod; ttCmd = "sh " + mod + "/tt.sh ";
        } catch (Throwable t) {
            ttCmd = "sh /data/adb/modules/thor_tuner/tt.sh ";   // never hang the page; show whatever root says
        } finally {
            ready.countDown();
        }
        try { crashLogs(); } catch (Throwable t) { }
    }

    // ---- crash logs (v5.6, "Send crash logs to developer", on by default): new crash.log entries, with personal info taken out by
    // tt.sh (app/game names and packages, addresses, serial), are posted to CRASH_URL: a report inbox that can only file reports on
    // CamdenDk/thor-tuner. The APK carries no token. Empty = keep them on the Thor (they go into the next error report).
    static final String CRASH_URL = "";
    void crashLogs() {
        File cf = new File(filesDir, "crash.txt");
        if (cf.length() > 0) { try (InputStream in = new java.io.FileInputStream(cf)) { ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[8192]; for (int n; (n = in.read(buf)) > 0 && b.size() < 65536; ) b.write(buf, 0, n);
            if (rootExec(ttCmd + "crashes add", b.toString("UTF-8")).trim().equals("ok")) cf.delete(); } catch (Throwable t) { } }
        if (CRASH_URL.isEmpty() || !rootExec("sed -n 's/^crash_send=//p' /data/adb/thor_tuner/config.prop", null).trim().matches("1?")) return;
        String pk = rootExec(ttCmd + "report pkgs", null).trim(); if (pk.startsWith("ERROR")) return;
        StringBuilder in = new StringBuilder();
        try { Object pm = getClass().getMethod("getPackageManager").invoke(this); Method info = pm.getClass().getMethod("getApplicationInfo", String.class, int.class), label = pm.getClass().getMethod("getApplicationLabel", Class.forName("android.content.pm.ApplicationInfo"));
            for (String p : pk.split("\n")) { try { in.append("L\t").append(p).append('\t').append(String.valueOf(label.invoke(pm, info.invoke(pm, p, 0))).replace('\t', ' ').replace('\n', ' ')).append('\n'); } catch (Throwable t) { } } } catch (Throwable t) { }
        String out = rootExec(ttCmd + "crashes new", in.toString()); if (!out.startsWith("size ")) return;
        int nl = out.indexOf('\n'); String size = out.substring(5, nl < 0 ? out.length() : nl).trim(), body = nl < 0 ? "" : out.substring(nl + 1);
        if (body.trim().isEmpty() || !size.matches("[0-9]+")) return;
        String ver = rootExec("sed -n 's/^version=//p' " + modDir + "/module.prop", null).trim();
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(CRASH_URL).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(10000); c.setDoOutput(true); c.setRequestMethod("POST"); c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("User-Agent", "ThorTuner");
            String js = "{\"title\":" + quote("Crash log (" + ver + ")") + ",\"body\":" + quote("```\n" + body + "\n```") + "}";
            try (OutputStream o = c.getOutputStream()) { o.write(js.getBytes("UTF-8")); }
            int rc = c.getResponseCode(); if (rc >= 200 && rc < 300) rootExec(ttCmd + "crashes ack " + size, null);
        } catch (Throwable t) { }
    }

    int installedVer() { return (int) Math.max(-1, parseNum(rootExec("sed -n 's/^versionCode=//p' /data/thor_tuner/module.prop", null))); }
    int bundledVer() {
        try {
            Object am = getClass().getMethod("getAssets").invoke(this);
            InputStream in = (InputStream) am.getClass().getMethod("open", String.class).invoke(am, "payload.prop");
            ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            in.close();
            for (String l : b.toString("UTF-8").split("\n")) if (l.startsWith("versionCode=")) return (int) parseNum(l.substring(12));
        } catch (Throwable t) { }
        return -1;
    }
    static long parseNum(String s) { try { return Long.parseLong(s.trim()); } catch (Exception e) { return -1; } }

    // Unpack the module (bundled in the APK as payload.tar) to /data/thor_tuner and run its no-Magisk installer.
    // Extracted beside the old copy and swapped in whole: writing over files a running daemon has open (thorgov.dex) crashes it.
    // Returns "" when the install did not produce a module.
    String selfInstall() {
        try {
            File tar = new File(filesDir, "payload.tar");
            Object am = getClass().getMethod("getAssets").invoke(this);
            InputStream in = (InputStream) am.getClass().getMethod("open", String.class).invoke(am, "payload.tar");
            try (FileOutputStream o = new FileOutputStream(tar)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            }
            in.close();
            // tar lives in the app's files dir, which root can read; extract and install as root via pservice.
            String n = "/data/thor_tuner.new", o = "/data/thor_tuner.old", m = "/data/thor_tuner";
            rootExec("rm -rf " + n + " && mkdir -p " + n + " && tar -xf " + tar.getAbsolutePath() + " -C " + n + " && [ -f " + n + "/tt.sh ]"
                    + " && rm -rf " + o + " && { [ ! -d " + m + " ] || mv " + m + " " + o + "; } && mv " + n + " " + m + " && rm -rf " + o
                    + " && sh " + m + "/install_nomagisk.sh", null);
            tar.delete();
            return rootExec("[ -f " + m + "/tt.sh ] && echo ok", null).trim().equals("ok") ? m : "";
        } catch (Throwable t) {
            return "";
        }
    }

    volatile int pickId = -1; volatile WebView pickWeb;
    @Override protected void onActivityResult(int req, int res, android.content.Intent data) {
        if (req != 41) return;
        final android.net.Uri u = res == -1 && data != null ? data.getData() : null;
        if (u == null) { pickDone("cancelled"); return; }
        new Thread(() -> {
            File f = new File(filesDir, "pick.dll");
            try (InputStream in = getContentResolver().openInputStream(u); OutputStream o = new FileOutputStream(f)) { byte[] b = new byte[65536]; for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n); }
            catch (Throwable t) { f.delete(); pickDone("couldn't read that file"); return; }
            try { ready.await(); } catch (InterruptedException e) { return; }
            String out = rootExec(ttCmd + "fgdll set " + f.getAbsolutePath(), null); f.delete(); pickDone(out.trim());
        }, "pick-dll").start();
    }
    void pickDone(String r) { final WebView w = pickWeb; final int id = pickId; if (w == null || id < 0) return; pickId = -1; js(w, "done(" + id + "," + quote(r) + ")"); }

    // the page polls tt.sh status (a root shell) every 1-4 s: stop its timers whenever the app isn't on screen
    @Override protected void onPause() { super.onPause(); shown = false; hideBottom(); if (web != null) { web.onPause(); web.pauseTimers(); } }
    @Override protected void onResume() { super.onResume(); shown = true; if (web != null) { web.resumeTimers(); web.onResume(); web.evaluateJavascript("window.openPage&&openPage()", null); } showBottom(); } // v5.6: a banner tap asked for a page

    // ---- bottom screen (v5.0, user 2026-12-11 "make the app dual screen"): the same page in its #bottom layout, in a Presentation
    // on the second display while the app is open: live status, big page buttons that drive the top screen, recent captures.
    WebView bweb; Object pres;
    void showBottom() {
        if (pres != null) return;
        try {
            Object dm = getClass().getMethod("getSystemService", String.class).invoke(this, "display");
            Object[] ds = (Object[]) dm.getClass().getMethod("getDisplays", String.class).invoke(dm, "android.hardware.display.category.PRESENTATION");
            if (ds == null || ds.length == 0) return;
            android.app.Presentation p = new android.app.Presentation(this, (android.view.Display) ds[0]) { @Override public void onBackPressed() { MainActivity.this.onBackPressed(); } }; // keys go to the screen touched last: its own Back closed the remote and left the page above as it was
            bweb = page("#bottom"); p.setContentView(bweb); p.show(); pres = p; dual(true);
        } catch (Throwable t) { pres = null; WebView b = bweb; bweb = null; destroyWeb(b); }
    }
    void hideBottom() { try { if (pres != null) ((android.app.Presentation) pres).dismiss(); } catch (Throwable t) { } pres = null; WebView b = bweb; bweb = null; destroyWeb(b); dual(false); }
    // v5.6 audit: a dismissed Presentation left its WebView (renderer, JS timers, bridge) alive until GC; every onPause made a new one
    static void destroyWeb(WebView b) { if (b == null) return; try { b.stopLoading(); b.removeJavascriptInterface("Root"); b.loadUrl("about:blank"); b.destroy(); } catch (Throwable t) { } }
    @Override protected void onDestroy() { hideBottom(); WebView m = web; web = null; destroyWeb(m); super.onDestroy(); }
    void dual(boolean on) { js(web, "window.setDual&&setDual(" + on + ")"); } // top page: no sidebar while the bottom screen is its remote

    class Bridge {
        final WebView w; // the page that called: results go back to it
        Bridge(WebView w) { this.w = w; }
        // bottom screen -> top screen: open a page (or start the tour) up there
        @JavascriptInterface
        public void nav(final String page) { if (page.matches("[a-z]+")) js(web, "go(" + quote(page) + ")"); }
        // top screen -> bottom screen: highlight the page now open
        @JavascriptInterface
        public void cur(final String page) { if (!page.matches("[a-z]+")) return; at = page; js(bweb, "window.sel&&sel(" + quote(page) + ")"); }
        @JavascriptInterface
        public boolean dual() { return pres != null; }
        // Runs "tt.sh <args>" as root on a worker thread, then calls window.done(id, output) in the page.
        @JavascriptInterface
        public void tt(final int id, final String args, final String stdin) {
            // v5.6 audit: args become part of a root shell command line. Only plain words, numbers, package names and gallery paths
            // pass (no quotes, ; & | $ ` < > ( ) \ or newlines): a crafted file or app name shown in the page can't run a command as root
            if (args == null || !args.matches("[A-Za-z0-9 _.,:/#@+=%-]*")) { js(w, "done(" + id + "," + quote("ERROR bad request") + ")"); return; }
            new Thread(() -> {
                try { ready.await(); } catch (InterruptedException e) { return; }
                String out = rootExec(ttCmd + args, stdin);
                js(w, "done(" + id + "," + quote(out) + ")");
            }).start();
        }
        // ---- updates (user 2026-12-11): the page shows a banner when GitHub has a newer release; one tap downloads and installs it.
        // Check: {"mode":"magisk"|"nomagisk","ver":"<installed module version>","rel":<GitHub latest-release JSON or null>} to done(id).
        @JavascriptInterface
        public void updCheck(final int id) {
            new Thread(() -> {
                try { ready.await(); } catch (InterruptedException e) { return; }
                String rel = httpGet(REPO_API + "/releases/latest");
                String ver = rootExec("sed -n 's/^version=//p' " + modDir + "/module.prop", null).trim();
                String out = "{\"mode\":\"" + (usePserver ? "nomagisk" : "magisk") + "\",\"ver\":" + quote(ver) + ",\"rel\":" + (rel == null || !rel.trim().startsWith("{") ? "null" : rel) + "}";
                js(w, "done(" + id + "," + quote(out) + ")");
            }).start();
        }
        // Download one release asset and install it: Magisk = magisk --install-module (reboot to finish); no Magisk = the APK through
        // pservice, then the app is relaunched and swaps in the newer module it carries. Progress: updProg(pct). Result to done(id).
        @JavascriptInterface
        public void updInstall(final int id, final String url, final long size) {
            new Thread(() -> {
                String res;
                try { ready.await(); res = install(url, size); } catch (Throwable t) { res = "ERROR " + t.getMessage(); }
                js(w, "done(" + id + "," + quote(res) + ")");
            }).start();
        }
        // Lossless.dll for frame generation (user 2026-12-12: "set it in the Thor app"): the system file picker; the file is copied into
        // the app's own folder, then root moves it to /data/adb/thor_tuner (tt.sh fgdll set checks the size and the DLL header). done(id, result)
        @JavascriptInterface
        public void pickDll(final int id) {
            pickId = id; pickWeb = w;
            ui(() -> { try { android.content.Intent i = new android.content.Intent("android.intent.action.OPEN_DOCUMENT"); i.addCategory("android.intent.category.OPENABLE"); i.setType("*/*"); startActivityForResult(i, 41); }
                catch (Throwable t) { pickDone("no file picker"); } });
        }
        // v5.6: links in the page (GitHub issues for error reports, Ko-fi in About) open in the browser; only these two places
        @JavascriptInterface
        public boolean open(final String u) {
            if (u == null || !(u.startsWith("https://github.com/CamdenDk/thor-tuner/") || u.equals("https://ko-fi.com/camdendk") || u.equals("https://buymeacoffee.com/camdendk"))) return false;
            ui(() -> { try { startActivity(new android.content.Intent("android.intent.action.VIEW", android.net.Uri.parse(u)).addFlags(0x10000000)); } catch (Throwable t) { } });
            return true;
        }
        // About > Share Thor Tuner: Android share sheet with a fixed text + the repo link (no page-supplied text)
        @JavascriptInterface
        public boolean shareApp() {
            ui(() -> { try { startActivity(android.content.Intent.createChooser(new android.content.Intent("android.intent.action.SEND").setType("text/plain").putExtra("android.intent.extra.TEXT", "Thor Tuner: free all-in-one tuning for the AYN Thor, no root needed. https://github.com/CamdenDk/thor-tuner"), "Share Thor Tuner").addFlags(0x10000000)); } catch (Throwable t) { } });
            return true;
        }
        // the crash-log setting is shown only once there is a report inbox to send to
        @JavascriptInterface
        public boolean crashInbox() { return !CRASH_URL.isEmpty(); }
        @JavascriptInterface
        public void reboot() { new Thread(() -> rootExec("svc power reboot || reboot", null)).start(); }

        // App names for the Background page: {"pkg":"Label",...} (targetSdk 29: every package is visible)
        @JavascriptInterface
        public String labels(String pkgs) {
            StringBuilder b = new StringBuilder("{");
            Object pm = null; Method info = null, label = null; // reflection: built against stubs, no SDK
            try {
                pm = MainActivity.this.getClass().getMethod("getPackageManager").invoke(MainActivity.this);
                info = pm.getClass().getMethod("getApplicationInfo", String.class, int.class);
                label = pm.getClass().getMethod("getApplicationLabel", Class.forName("android.content.pm.ApplicationInfo"));
            } catch (Exception e) { }
            for (String p : pkgs.split(",")) {
                if (p.isEmpty()) continue;
                String l;
                try { l = String.valueOf(label.invoke(pm, info.invoke(pm, p, 0))); } catch (Exception e) { l = p; }
                b.append(b.length() > 1 ? "," : "").append(quote(p)).append(':').append(quote(l));
            }
            return b.append('}').toString();
        }
        // v5.7 Apps page: app logos {"pkg":"data:image/png;base64,...",...}, 96 px (reflection: built against stubs, no SDK)
        @JavascriptInterface
        public String icons(String pkgs) {
            StringBuilder b = new StringBuilder("{");
            try {
                Object pm = MainActivity.this.getClass().getMethod("getPackageManager").invoke(MainActivity.this);
                Method gi = pm.getClass().getMethod("getApplicationIcon", String.class);
                Class<?> bmc = Class.forName("android.graphics.Bitmap"), cfg = Class.forName("android.graphics.Bitmap$Config"), cvc = Class.forName("android.graphics.Canvas"),
                    dc = Class.forName("android.graphics.drawable.Drawable"), cf = Class.forName("android.graphics.Bitmap$CompressFormat");
                Object argb = cfg.getField("ARGB_8888").get(null), png = cf.getField("PNG").get(null);
                Method cb = bmc.getMethod("createBitmap", int.class, int.class, cfg), cmp = bmc.getMethod("compress", cf, int.class, java.io.OutputStream.class), rec = bmc.getMethod("recycle"),
                    sb = dc.getMethod("setBounds", int.class, int.class, int.class, int.class), dr = dc.getMethod("draw", cvc),
                    enc = Class.forName("android.util.Base64").getMethod("encodeToString", byte[].class, int.class);
                java.lang.reflect.Constructor<?> cc = cvc.getConstructor(bmc);
                for (String p : pkgs.split(",")) {
                    if (p.isEmpty()) continue;
                    try {
                        Object d = gi.invoke(pm, p), bm = cb.invoke(null, 96, 96, argb);
                        sb.invoke(d, 0, 0, 96, 96); dr.invoke(d, cc.newInstance(bm));
                        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); cmp.invoke(bm, png, 100, o); rec.invoke(bm);
                        b.append(b.length() > 1 ? "," : "").append(quote(p)).append(':').append(quote("data:image/png;base64," + enc.invoke(null, o.toByteArray(), 2))); // 2 = NO_WRAP
                    } catch (Throwable t) { }
                }
            } catch (Throwable t) { }
            return b.append('}').toString();
        }
    }

    // ---- updates ----
    static final String REPO_API = "https://api.github.com/repos/CamdenDk/thor-tuner", DL = "https://github.com/CamdenDk/thor-tuner/releases/download/";
    static String httpGet(String u) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(10000); c.setRequestProperty("User-Agent", "ThorTuner"); c.setRequestProperty("Accept", "application/vnd.github+json");
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) { ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[16384]; for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n); return b.toString("UTF-8"); }
        } catch (Exception e) { return null; }
    }
    String install(String url, long size) throws Exception {
        // only this repo's release files; the asset name decides what it is
        if (!url.startsWith(DL) || url.contains("..")) return "ERROR not a Thor Tuner release file";
        String name = url.substring(url.lastIndexOf('/') + 1);
        boolean zip = name.endsWith("-Magisk.zip"), apk = name.endsWith("-No-Magisk.apk");
        if (!(zip && !usePserver) && !(apk && usePserver)) return "ERROR wrong file for this install";
        File f = new File(filesDir, zip ? "update.zip" : "update.apk");
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection(); // github -> its file host: https to https, followed
        c.setConnectTimeout(10000); c.setReadTimeout(20000); c.setRequestProperty("User-Agent", "ThorTuner");
        if (c.getResponseCode() != 200) return "ERROR download failed (HTTP " + c.getResponseCode() + ")";
        long got = 0; int last = -1;
        try (InputStream in = c.getInputStream(); FileOutputStream o = new FileOutputStream(f)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) { o.write(buf, 0, n); got += n; int pct = size > 0 ? (int) (got * 100 / size) : 0;
                if (pct != last) { last = pct; js(web, "updProg(" + pct + ")"); } }
        }
        if (size > 0 && got != size) { f.delete(); return "ERROR download incomplete, try again"; }
        f.setReadable(true, false);
        if (zip) {
            String out = rootExec("magisk --install-module " + f.getAbsolutePath() + " 2>&1", null); f.delete();
            return out.contains("Done") ? "reboot" : "ERROR " + out.trim().replaceAll("[\\s\\S]*\\n", "");
        }
        // pm install replaces this app and kills it: run detached as root, then start the new version, which updates the module
        rootExec("(pm install -r " + f.getAbsolutePath() + " && am start -n dev.claude.thortuner/.MainActivity; rm -f " + f.getAbsolutePath() + ") >/dev/null 2>&1 &", null);
        return "restart";
    }

    // ---- root channel ----

    String rootExec(String cmd, String stdin) {
        return usePserver ? pserverExec(cmd, stdin) : suExec(cmd, stdin);
    }

    // Magisk path: su -c, feeding stdin on the process's input stream.
    // v5.6 audit: at most 6 root shells at once (the page fires several calls together) and none may hang the page forever: a
    // watchdog kills a call still running after 120 s (theme ~20 s, recommended ~40 s are the longest)
    static final java.util.concurrent.Semaphore SU_SLOTS = new java.util.concurrent.Semaphore(6);
    static String suExec(String cmd, String stdin) { return suExec(cmd, stdin, 120000); }
    static String suExec(String cmd, String stdin, long timeoutMs) {
        try { SU_SLOTS.acquire(); } catch (InterruptedException e) { return "ERROR interrupted"; }
        final Process[] pp = new Process[1]; final boolean[] killed = {false};
        Thread dog = new Thread(() -> { try { Thread.sleep(timeoutMs); synchronized (pp) { if (pp[0] != null) { killed[0] = true; pp[0].destroy(); } } } catch (InterruptedException e) { } }, "su-timeout");
        try {
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start(); synchronized (pp) { pp[0] = p; } dog.setDaemon(true); dog.start();
            OutputStream o = p.getOutputStream();
            if (stdin != null) o.write(stdin.getBytes("UTF-8"));
            o.close();
            InputStream in = p.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            p.waitFor();
            return killed[0] ? "ERROR timed out" : b.toString("UTF-8");
        } catch (Exception e) {
            return killed[0] ? "ERROR timed out" : "ERROR " + e;
        } finally { synchronized (pp) { pp[0] = null; } dog.interrupt(); SU_SLOTS.release(); }
    }

    // v5.6 audit: an su binary on PATH isn't root (a stub su, root denied, or a Magisk that lost the grant left the app on a dead
    // channel with pservice never tried). Real root = su -c id answers uid=0 within 15 s (the first Magisk grant can take a moment)
    boolean probeSu() {
        try {
            Process p = new ProcessBuilder("sh", "-c", "command -v su").redirectErrorStream(true).start();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            InputStream in = p.getInputStream(); byte[] buf = new byte[256];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            p.waitFor();
            if (b.toString("UTF-8").trim().isEmpty()) return false;
        } catch (Exception e) { return false; }
        return suExec("id", null, 15000).contains("uid=0");
    }

    // No-Magisk path: AYN's pservice. transact(0, {cmd, "0"}) runs the command as root via popen and returns its
    // output bytes - the same call Thor settings' "Run script as Root" uses. pservice has no stdin channel, so a
    // command that needs stdin reads it from a file in our own dir (root can read it) via a redirect.
    boolean bindPserver() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object b = sm.getMethod("getService", String.class).invoke(null, "PServerBinder");
            if (b == null) return false;
            boolean alive = (Boolean) b.getClass().getMethod("isBinderAlive").invoke(b);
            if (alive) { pserver = b; return true; }
        } catch (Throwable t) { }
        return false;
    }

    String pserverExec(String cmd, String stdin) {
        File f = null;
        try {
            if (stdin != null) { // one file per call: the page runs several commands at once
                f = File.createTempFile("stdin", null, filesDir);
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(stdin.getBytes("UTF-8")); }
                cmd = cmd + " < " + f.getAbsolutePath();
            }
            Object b = pserver;
            if (b == null || !(Boolean) b.getClass().getMethod("isBinderAlive").invoke(b)) { if (!bindPserver()) return "ERROR pservice unavailable"; b = pserver; }
            Class<?> pc = Class.forName("android.os.Parcel");
            Method obtain = pc.getMethod("obtain");
            Object data = obtain.invoke(null), reply = obtain.invoke(null);
            try {
                pc.getMethod("writeStringArray", String[].class).invoke(data, (Object) new String[]{cmd, "0"});
                b.getClass().getMethod("transact", int.class, pc, pc, int.class).invoke(b, 0, data, reply, 0);
                byte[] out = (byte[]) pc.getMethod("createByteArray").invoke(reply);
                return out == null ? "" : new String(out, "UTF-8");
            } finally {
                pc.getMethod("recycle").invoke(data); pc.getMethod("recycle").invoke(reply);
            }
        } catch (Throwable t) {
            return "ERROR " + t;
        } finally {
            if (f != null) f.delete();
        }
    }

    // Android 9+ blocks a normal app from reflecting @hide APIs (ServiceManager, Parcel.writeStringArray). This is
    // the standard bootstrap: look the hidden methods up through Method objects of Class itself, so the hidden-API
    // check sees the platform (not us) as the caller, then whitelist everything with setHiddenApiExemptions.
    static void exemptHiddenApi() {
        try {
            Method getDeclaredMethod = Class.class.getDeclaredMethod("getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntime = (Class<?>) Class.class.getDeclaredMethod("forName", String.class).invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(vmRuntime, "getRuntime", null);
            Method setExemptions = (Method) getDeclaredMethod.invoke(vmRuntime, "setHiddenApiExemptions", new Class[]{String[].class});
            Object runtime = getRuntime.invoke(null);
            setExemptions.invoke(runtime, new Object[]{new String[]{"L"}});
        } catch (Throwable t) { }
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && web != null) immersive(web);
    }
}
