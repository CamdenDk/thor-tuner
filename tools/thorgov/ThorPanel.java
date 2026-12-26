import android.view.WindowManager;
import java.io.*;
import java.lang.reflect.*;

/**
 * The panel of Apps and Guide for games that draw on both screens (see Deck): a window above the game's bottom window, showing a display of its own
 * on which the app runs. A process of its own, because Android only makes such a display for a caller whose uid has a package ("android" = uid 1000)
 * and Thor Manager is root. Started by Deck as uid 1000 from /data/local/tmp (uid 1000 can't read the module folder).
 * Its input: h = hide (the app stops drawing, its sound goes on), s = show, k = out of the way for the keyboard (which lies lower; the app keeps running), b = back. It ends when its input does (Thor Manager gone or done with it); the display and the app on it end with it.
 * Prints "display <id>" once it is up, or "error <why>".
 */
class ThorPanel {
    static Class<?> pc, pp; static Method obtain, setDisp, recycle, inject; static Object im; static volatile int vd = -1; static Object display; static boolean said;
    public static void main(String[] a) {
        try {
            Class.forName("android.os.Looper").getMethod("prepareMainLooper").invoke(null);
            Class<?> at = Class.forName("android.app.ActivityThread"); Object ctx = at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));
            Object dm = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "display"), disp = dm.getClass().getMethod("getDisplay", int.class).invoke(dm, Integer.parseInt(a[0]));
            Object pt = Class.forName("android.graphics.Point").newInstance(); disp.getClass().getMethod("getRealSize", pt.getClass()).invoke(disp, pt); final int w = pt.getClass().getField("x").getInt(pt), h = pt.getClass().getField("y").getInt(pt);
            android.content.Context dc = (android.content.Context) ctx.getClass().getMethod("createDisplayContext", Class.forName("android.view.Display")).invoke(ctx, disp); WindowManager wm = (WindowManager) dc.getSystemService("window");
            Object res = dc.getClass().getMethod("getResources").invoke(dc), met = res.getClass().getMethod("getDisplayMetrics").invoke(res); final int dpi = met.getClass().getField("densityDpi").getInt(met);
            pc = Class.forName("android.view.MotionEvent$PointerCoords"); pp = Class.forName("android.view.MotionEvent$PointerProperties"); Class<?> me = Class.forName("android.view.MotionEvent");
            obtain = me.getMethod("obtain", long.class, long.class, int.class, int.class, Array.newInstance(pp, 0).getClass(), Array.newInstance(pc, 0).getClass(), int.class, int.class, float.class, float.class, int.class, int.class, int.class, int.class);
            setDisp = me.getMethod("setDisplayId", int.class); recycle = me.getMethod("recycle"); im = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null);
            inject = im.getClass().getMethod("injectInputEvent", Class.forName("android.view.InputEvent"), int.class);
            android.view.SurfaceView v = new android.view.SurfaceView(dc); v.setZOrderOnTop(true); v.getHolder().setFixedSize(w, h);
            v.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
                public void surfaceCreated(android.view.SurfaceHolder x) { surface(dm, x.getSurface(), w, h, dpi); }
                public void surfaceChanged(android.view.SurfaceHolder x, int f, int b, int c) { }
                public void surfaceDestroyed(android.view.SurfaceHolder x) { try { if (display != null) display.getClass().getMethod("setSurface", android.view.Surface.class).invoke(display, (Object) null); } catch (Throwable t) { } } });
            v.setOnTouchListener((x, e) -> { if (vd > 0) touch(e, w, h); return true; });
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, 2024, 8 | 256 | 512 | 0x01000000, -3); lp.gravity = 48 | 3; lp.setTitle("ThorPanel"); // not focusable, whole screen, hardware drawn
            wm.addView(v, lp);
            Thread in = new Thread(() -> { try { int k; while ((k = System.in.read()) >= 0) { final int q = k; if (k == 'h' || k == 's') v.post(() -> v.setVisibility(q == 's' ? 0 : 8)); else if (k == 'k' || k == 'b') v.post(() -> { lp.x = q == 'k' ? w * 2 : 0; try { wm.updateViewLayout(v, lp); } catch (Throwable t) { say("note move: " + why(t)); } }); } } catch (IOException e) { } System.exit(0); }, "in"); in.setDaemon(true); in.start();
            Class.forName("android.os.Looper").getMethod("loop").invoke(null);
        } catch (Throwable t) { say("error " + why(t)); System.exit(1); }
    }
    static Throwable why(Throwable t) { while (t.getCause() != null) t = t.getCause(); return t; }
    static void say(String s) { System.out.println(s); System.out.flush(); }
    static void surface(Object dm, android.view.Surface s, int w, int h, int dpi) {
        try {
            if (display != null) { display.getClass().getMethod("setSurface", android.view.Surface.class).invoke(display, s); return; }
            // own content, touch, its apps end with it (else they would land on the top screen, over the game), trusted. Not public: a game must not find a third screen
            display = dm.getClass().getMethod("createVirtualDisplay", String.class, int.class, int.class, int.class, android.view.Surface.class, int.class).invoke(dm, "ThorPanel", w, h, dpi, s, 8 | 64 | 256 | 1024);
            Object d = display.getClass().getMethod("getDisplay").invoke(display); vd = (Integer) d.getClass().getMethod("getDisplayId").invoke(d);
            try { Object iw = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null); iw.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(iw, vd, 1); } // 1 = the keyboard belongs to the top screen, as for the
            catch (Throwable t) { say("note keyboard: " + why(t)); } //   bottom one: Thor Keys then draws on the bottom screen. Always set: Android remembers it per display name
            say("display " + vd);
        } catch (Throwable t) { say("error " + why(t)); System.exit(1); }
    }
    static void touch(android.view.MotionEvent e, int w, int h) { // the same touch on the panel's display: every pointer, same action and times
        try {
            int n = Math.min(10, e.getPointerCount()); Object ca = Array.newInstance(pc, n), pa = Array.newInstance(pp, n);
            for (int i = 0; i < n; i++) { Object c = pc.newInstance(), p = pp.newInstance(); pp.getField("id").setInt(p, e.getPointerId(i)); pp.getField("toolType").setInt(p, 1);
                pc.getField("x").setFloat(c, Math.max(0, Math.min(w - 1, e.getX(i)))); pc.getField("y").setFloat(c, Math.max(0, Math.min(h - 1, e.getY(i)))); pc.getField("pressure").setFloat(c, 1f); pc.getField("size").setFloat(c, 1f);
                Array.set(ca, i, c); Array.set(pa, i, p); }
            Object ev = obtain.invoke(null, e.getDownTime(), e.getEventTime(), e.getAction(), n, pa, ca, 0, 0, 1f, 1f, 0, 0, 0x1002, 0);
            setDisp.invoke(ev, vd); inject.invoke(im, ev, 0); recycle.invoke(ev);
        } catch (Throwable t) { if (!said) { said = true; say("note touch: " + why(t)); } }
    }
}
