package dev.claude.thortuner;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

// Thor Tuner control panel: the UI is assets/index.html; it drives the module's tt.sh through root (su).
public class MainActivity extends Activity {
    static final String TT = "sh /data/adb/modules/thor_tuner/tt.sh ";
    WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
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
        web.loadUrl("file:///android_asset/index.html");
    }

    // the page polls tt.sh status (a root shell) every 1-4 s: stop its timers whenever the app isn't on screen
    @Override protected void onPause() { super.onPause(); if (web != null) { web.onPause(); web.pauseTimers(); } }
    @Override protected void onResume() { super.onResume(); if (web != null) { web.resumeTimers(); web.onResume(); } }

    class Bridge {
        // Runs "tt.sh <args>" as root on a worker thread, then calls window.done(id, output) in the page.
        @JavascriptInterface
        public void tt(final int id, final String args, final String stdin) {
            new Thread(() -> {
                String out = run(TT + args, stdin);
                web.post(() -> web.evaluateJavascript("done(" + id + "," + quote(out) + ")", null));
            }).start();
        }
        // App names for the Background page: {"pkg":"Label",...} (targetSdk 29: every package is visible)
        @JavascriptInterface
        public String labels(String pkgs) {
            StringBuilder b = new StringBuilder("{");
            Object pm = null; java.lang.reflect.Method info = null, label = null; // reflection: built against stubs, no SDK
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

    static String run(String cmd, String stdin) {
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
