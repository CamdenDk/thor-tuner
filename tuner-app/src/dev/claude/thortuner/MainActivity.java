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
    volatile String ttCmd;
    final CountDownLatch ready = new CountDownLatch(1);
    volatile boolean usePserver;     // true = send commands to PServerBinder; false = su -c
    volatile Object pserver;         // cached IBinder
    File filesDir;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        try { filesDir = (File) getClass().getMethod("getFilesDir").invoke(this); } catch (Exception e) { }
        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // Only the bundled page may run: it has a root bridge, so never navigate anywhere else.
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) { return true; }
        });
        web.addJavascriptInterface(new Bridge(), "Root");
        setContentView(web);
        new Thread(this::initRoot, "init-root").start();
        web.loadUrl("file:///android_asset/index.html");
    }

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
            ttCmd = "sh " + mod + "/tt.sh ";
        } catch (Throwable t) {
            ttCmd = "sh /data/adb/modules/thor_tuner/tt.sh ";   // never hang the page; show whatever root says
        } finally {
            ready.countDown();
        }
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

    // the page polls tt.sh status (a root shell) every 1-4 s: stop its timers whenever the app isn't on screen
    @Override protected void onPause() { super.onPause(); if (web != null) { web.onPause(); web.pauseTimers(); } }
    @Override protected void onResume() { super.onResume(); if (web != null) { web.resumeTimers(); web.onResume(); } }

    class Bridge {
        // Runs "tt.sh <args>" as root on a worker thread, then calls window.done(id, output) in the page.
        @JavascriptInterface
        public void tt(final int id, final String args, final String stdin) {
            new Thread(() -> {
                try { ready.await(); } catch (InterruptedException e) { return; }
                String out = rootExec(ttCmd + args, stdin);
                web.post(() -> web.evaluateJavascript("done(" + id + "," + quote(out) + ")", null));
            }).start();
        }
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
    }

    // ---- root channel ----

    String rootExec(String cmd, String stdin) {
        return usePserver ? pserverExec(cmd, stdin) : suExec(cmd, stdin);
    }

    // Magisk path: su -c, feeding stdin on the process's input stream.
    static String suExec(String cmd, String stdin) {
        try {
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            OutputStream o = p.getOutputStream();
            if (stdin != null) o.write(stdin.getBytes("UTF-8"));
            o.close();
            InputStream in = p.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            p.waitFor();
            return b.toString("UTF-8");
        } catch (Exception e) {
            return "ERROR " + e;
        }
    }

    boolean probeSu() {
        try {
            Process p = new ProcessBuilder("sh", "-c", "command -v su").redirectErrorStream(true).start();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            InputStream in = p.getInputStream(); byte[] buf = new byte[256];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            p.waitFor();
            return b.toString("UTF-8").trim().length() > 0;
        } catch (Exception e) { return false; }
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
        if (hasFocus) web.setSystemUiVisibility(0x1000 | 0x4 | 0x2 | 0x400 | 0x200 | 0x100); // immersive fullscreen
    }
}
