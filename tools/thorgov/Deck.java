import android.view.View;
import android.view.WindowManager;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.regex.*;

/**
 * Apps and Guide in Thor Manager (v6.2).
 * A real Android app runs on the bottom screen while the game keeps the top one.
 *  - The game keeps the gamepad: Android gives the controls to the display touched last. The handle's window is told about every touch
 *    beside it (ACTION_OUTSIDE) and back() returns the focus to the game some ms later, the finger still down. While the gamepad rests it waits a moment
 *    first, so that a text field can open the keyboard (waitTyping).
 *  - Every start and removal happens under ThorGov.focusGuard (Android 13 aborts when the bottom display has no focusable window).
 *  - A game that draws on both screens (DS, 3DS): its bottom window lies above every activity there, so the app runs on a display of its own, shown in a
 *    window of ours above the game's (the panel, a process of its own: ThorPanel). The game plays on. Only if that display can't be made does the app open on the top screen, the game
 *    waiting under it (openTop, backToGame, watch).
 *  - Guide: the running game's name -> Steam's guides, StrategyWiki (its API) and ready searches, all opened in the user's own browser.
 *    No search engine is read by us: DuckDuckGo answers programs with a bot check (2026-12-26), which is a no.
 */
class Deck {
    static volatile String pkg;                 // the app on the bottom screen, null = none
    static volatile boolean busy, toApp;        // opening/hiding; toApp = the gamepad plays the app instead of the game
    static volatile long shownAt, goneAt, touchedAt, backAt; static volatile int page, nextPage; // Thor Manager page: 0 none, 1 Apps, 2 Guide
    static final java.util.concurrent.ExecutorService ex = pool("deck"), fx = pool("deckfocus"), net = java.util.concurrent.Executors.newFixedThreadPool(3, r -> { Thread t = new Thread(r, "guide"); t.setDaemon(true); return t; });
    static java.util.concurrent.ExecutorService pool(String n) { return java.util.concurrent.Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, n); t.setDaemon(true); return t; }); }
    static final File PROP = new File(ThorGov.D + "/deck.prop"); static Properties prop;
    static synchronized Properties prop() { if (prop == null) { prop = new Properties(); try (InputStream in = new FileInputStream(PROP)) { prop.load(in); } catch (Exception e) { } } return prop; }
    static synchronized void put(String k, String v) { Properties p = prop(); if (v == null ? p.remove(k) == null : v.equals(p.setProperty(k, v))) return; ThorGov.save(p, PROP.getPath()); }
    static boolean active() { return pkg != null; }
    static void log(String s) { ThorGov.log("apps: " + s); }
    static void say(String s) { log(s); ThorGov.note(s); } // every tap that can't do what was asked says why, on screen and in the log
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { } }

    // ---------------- running programs (no shell in between: names and addresses can hold anything)
    static String exec(String... cmd) {
        try { Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start(); p.getOutputStream().close(); String o = ThorGov.slurp(p.getInputStream()); p.waitFor(); return o; } catch (Exception e) { return "Error: " + e; }
    }

    // ---------------- focus: the gamepad stays with the game
    static int focusDisp() { // the display that gets the gamepad
        try { if (ThorGov.inputSvc == null) ThorGov.inputSvc = ThorGov.svc("input"); return focusIn(ThorGov.dump(ThorGov.inputSvc)); } catch (Throwable t) { return -1; }
    }
    static int focusIn(String d) { int i = d.indexOf("FocusedDisplayId:"); if (i < 0) return -1; int e = d.indexOf('\n', i); return (int) ThorGov.num(d.substring(i + 17, e < 0 ? d.length() : e).trim(), -1); }
    static boolean gameOnTop() { String t = ThorGov.vis[0]; return t != null && !ThorGov.isHome(t); }
    static boolean holdsFocus() { return pkg != null && !toApp && !typing && gameOnTop() && !ThorGov.paused && !ThorGov.pauseBusy; } // a frozen game given input would ANR
    /** The game's task to the front of the top screen, which gets the focus. Only ever for the top screen: Android first brings the launcher
     *  forward there (startActivityFromRecents, moveHomeRootTaskToFront), so with the bottom app's task the game was gone. */
    static boolean gameFront(int task) {
        try { ThorGov.atm.getClass().getMethod("startActivityFromRecents", int.class, Class.forName("android.os.Bundle")).invoke(ThorGov.atm, task, null); return true; } catch (Throwable t) { log("game to the front failed: " + (t.getCause() != null ? t.getCause() : t)); return false; }
    }
    static void appFocus(int task) { try { ThorGov.atm.getClass().getMethod("setFocusedTask", int.class).invoke(ThorGov.atm, task); } catch (Throwable t) { log("focus: " + (t.getCause() != null ? t.getCause() : t)); } }
    static void back() { if (ThorGov.topTaskId > 0 && gameFront(ThorGov.topTaskId)) backAt = System.currentTimeMillis(); }
    static int backs; static long backMs;
    static void touched() { // a finger came down on the app: Android moves the focus some ms later, take it back at once
        touchedAt = System.currentTimeMillis(); if (!holdsFocus()) return;
        fx.execute(() -> { if (!playing() && !waitTyping()) return; long t0 = System.nanoTime();
            for (int i = 0; i < 25 && holdsFocus(); i++) { if (focusDisp() > 0) { back(); long ms = (System.nanoTime() - t0) / 1000000; backs++; backMs += ms; if (backs <= 3 || backs % 50 == 0) log("controls back to the game " + ms + " ms after the touch (" + backs + " touches, " + backMs / backs + " ms on average)"); return; } sleep(6); } });
    }

    // Typing in the app: Android only opens the keyboard for the window with the focus, and that went back to the game before the finger was up (search and
    // login fields did nothing). So while the gamepad rests, a touch leaves the app the focus for a moment; a keyboard that opens keeps it until it closes.
    static volatile boolean typing;
    static boolean playing() { return !ThorGov.held.isEmpty() || System.currentTimeMillis() - ThorGov.padAt < 1500 || ThorGov.grabRes && java.util.Objects.equals(ThorGov.grabPkg, ThorGov.vis[0]); } // grabRes: the game reads the pad itself, we can't see it
    static boolean imeWanted() { try { return ThorGov.kbUp || ThorGov.dump(ThorGov.svc("input_method")).contains("mShowRequested=true"); } catch (Throwable t) { return false; } }
    /** On "deckfocus". False = the app has the keyboard now, or nothing to give back. */
    static boolean waitTyping() {
        long t0 = System.currentTimeMillis(); boolean ask = false;
        while (holdsFocus() && !playing()) { long q = System.currentTimeMillis() - Math.max(t0, touchedAt); if (ThorGov.kbUp || ask) { typing = true; break; } if (q > 700) { if (!(ask = imeWanted())) return true; } else sleep(30); }
        if (!typing) return true; log("keyboard for the app: the controls stay with it until it closes");
        Thread t = new Thread(() -> { int gone = 0; sleep(1200); while (gone < 2 && pkg != null) { gone = imeWanted() ? 0 : gone + 1; sleep(250); } typing = false; if (holdsFocus()) fx.execute(() -> { if (holdsFocus() && focusDisp() > 0) { back(); log("keyboard closed: controls back to the game"); } }); }, "typing"); t.setDaemon(true); t.start(); return false;
    }

    // ---------------- tasks
    static String pkgOf(Object comp) throws Exception { return comp == null ? "" : (String) comp.getClass().getMethod("getPackageName").invoke(comp); }
    /** {task, display} of the task that belongs to p or shows it now (Settings' search is another package in Settings' task); null = not running. With top: only if the task shows that package. */
    static int[] taskOf(String p) { return taskOf(p, null); }
    static int[] taskOf(String p, String top) {
        try { if (ThorGov.getTasksM == null) ThorGov.visibleTop(); int[] r = null;
            for (Object t : (List<?>) ThorGov.getTasksM.invoke(ThorGov.atm, ThorGov.getTasksA)) { Class<?> c = t.getClass(); String ba = pkgOf(c.getField("baseActivity").get(t)), to = pkgOf(c.getField("topActivity").get(t));
                if (!p.equals(ba) && !p.equals(to) || top != null && !top.equals(to)) continue; int[] q = {c.getField("taskId").getInt(t), c.getField("displayId").getInt(t)}; if (r == null || r[1] == 0 && q[1] != 0) r = q; }
            return r; } catch (Throwable t) { return null; }
    }
    static boolean onDisp(String p, int d) { int[] t = taskOf(p); return t != null && t[1] == d; }
    static void order(int task, boolean front) throws Exception { // in front of or behind everything on its own display; moves no focus
        Class<?> w = Class.forName("android.window.WindowContainerTransaction"), k = Class.forName("android.window.WindowContainerToken"); Object tr = w.getConstructor().newInstance(); boolean any = false;
        for (Object t : (List<?>) ThorGov.getTasksM.invoke(ThorGov.atm, ThorGov.getTasksA)) if (t.getClass().getField("taskId").getInt(t) == task) { w.getMethod("reorder", k, boolean.class).invoke(tr, t.getClass().getField("token").get(t), front); any = true; }
        if (!any) return; Object oc = ThorGov.atm.getClass().getMethod("getWindowOrganizerController").invoke(ThorGov.atm); oc.getClass().getMethod("applyTransaction", w).invoke(oc, tr);
    }

    /** An app that runs already, on another display: its window comes along. Android gave the link to it where it was, for a DS game behind the picture: a black screen (SmartTube). */
    static void bring(String p, int d) {
        try { int[] t = taskOf(p); if (t == null || t[1] == d) return; ThorGov.atm.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(ThorGov.atm, t[0], d); log(p + " moved from display " + t[1] + " to " + d); }
        catch (Throwable t) { log("move " + p + ": " + (t.getCause() != null ? t.getCause() : t)); }
    }

    // ---------------- the panel: a display of our own above a game's bottom window
    static volatile int vd = -1; static volatile boolean panelOn; static Process panelP;
    static int appDisp() { return panelOn ? vd : ThorGov.bottomDisplay(); } // where the app is
    /** Starts the panel's process (ThorPanel), true once its display is there. On "deck". */
    static boolean panelShow() {
        if (panelP != null && panelP.isAlive() && vd > 0) { if (!panelOn) panelSay('s'); panelOn = true; return true; } panelEnd();
        try {
            long t0 = System.currentTimeMillis(); String dex = "/data/local/tmp/thorpanel.dex", src = System.getenv("CLASSPATH"); // uid 1000 can't read the module folder
            exec("sh", "-c", "cp '" + src + "' " + dex + ".new && chmod 644 " + dex + ".new && mv " + dex + ".new " + dex);
            Process p = panelP = new ProcessBuilder("su", "1000", "-c", "CLASSPATH=" + dex + " exec taskset ff app_process / ThorPanel " + ThorGov.bottomDisplay()).redirectErrorStream(true).start(); String[] end = {null};
            Thread r = new Thread(() -> { try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream()))) { String l;
                while ((l = in.readLine()) != null) { if (l.startsWith("display ")) vd = (int) ThorGov.num(l.substring(8).trim(), -1); else if (end[0] == null || vd > 0) { log("panel: " + l); if (l.startsWith("error")) end[0] = l; } } } catch (IOException e) { }
                if (end[0] == null) end[0] = "ended"; if (panelP == p) { log("the panel ended by itself"); panelP = null; panelOn = false; vd = -1; } }, "panel"); r.setDaemon(true); r.start();
            while (vd < 0 && end[0] == null && System.currentTimeMillis() - t0 < 6000) sleep(20);
            if (vd < 0) { log("no panel: " + end[0]); panelEnd(); return false; }
            panelOn = true; log("panel ready after " + (System.currentTimeMillis() - t0) + " ms, display " + vd); return true;
        } catch (Throwable t) { log("panel failed: " + t); panelEnd(); return false; }
    }
    static void panelSay(char c) { try { OutputStream o = panelP.getOutputStream(); o.write(c); o.flush(); } catch (Exception e) { log("panel: " + e); } }
    static void panelEnd() { Process p = panelP; panelP = null; panelOn = false; vd = -1; if (p != null) { try { p.getOutputStream().close(); } catch (IOException e) { } try { if (!p.waitFor(700, java.util.concurrent.TimeUnit.MILLISECONDS)) p.destroy(); } catch (InterruptedException e) { } } } // the app on it ends too

    // ---------------- opening, hiding
    static void openApp(App a) { open(a.pkg, a.label, null, "am", "start", "--display", "D", "--activity-no-animation", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-f", "0x10200000", "-n", a.pkg + "/" + a.cls); }
    /** A link opens in the app it belongs to: YouTube in the YouTube app you have, everything else in your default browser. Android is asked at every tap,
     *  so an app installed or removed a second ago counts. An app that is missing or won't start: the browser. */
    static void openUrl(String url) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return;
        ex.execute(() -> { String c = isYt(url) ? ytApp(url) : null; if (c == null) { openWeb(url); return; }
            String p = c.substring(0, c.indexOf('/')); log("YouTube link: " + c); ThorGov.note("Opening in " + ThorGov.appName(p));
            open(p, ThorGov.appName(p), () -> openWeb(url), "am", "start", "--display", "D", "--activity-no-animation", "-a", "android.intent.action.VIEW", "-c", "android.intent.category.BROWSABLE", "-d", url.replace("://m.youtube.", "://www.youtube."), "-n", c); });
    }
    static void openWeb(String url) {
        String b = browser(); if (b == null) { say("No app on this Thor can open web links"); return; }
        ThorGov.note("Opening in " + ThorGov.appName(b));
        open(b, ThorGov.appName(b), null, "am", "start", "--display", "D", "--activity-no-animation", "-a", "android.intent.action.VIEW", "-d", url, "-p", b, "--es", "com.android.browser.application_id", "dev.claude.thortuner"); // the id: the browser reuses its guide tab
    }
    static final Pattern COMP = Pattern.compile("(?m)^\\s*([\\w.]+/[\\w.$]+)\\s*$");
    static List<String> comps(String out) { List<String> l = new ArrayList<>(); Matcher m = COMP.matcher(out); while (m.find()) l.add(m.group(1)); return l; }
    static List<String> handlers(String verb, String url, String... flags) { List<String> a = new ArrayList<>(Arrays.asList("cmd", "package", verb, "--brief")); a.addAll(Arrays.asList(flags)); a.addAll(Arrays.asList("-a", "android.intent.action.VIEW", "-c", "android.intent.category.BROWSABLE", "-d", url)); return comps(exec(a.toArray(new String[0]))); }
    static boolean isYt(String url) { String h = host(url); return h.equals("youtube.com") || h.endsWith(".youtube.com") || h.equals("youtu.be"); }
    static String ytApp(String url) {
        url = url.replace("://m.youtube.", "://www.youtube."); List<String> def = handlers("resolve-activity", url), all = handlers("query-activities", url, "--query-flags", "131072"); // MATCH_ALL: without it Android hides YouTube apps that Google didn't sign (Morphe, ReVanced)
        return ytPick(def.isEmpty() ? null : def.get(def.size() - 1), all, handlers("query-activities", "https://example.com", "--query-flags", "131072")); }
    static final String[] YT = {"youtube", "newpipe", "pipepipe", "tubular", "libretube", "grayjay", "smarttube"};
    static final Pattern YT_NOT = Pattern.compile("youtube\\.(music|kids|creator|unplugged)|download");
    /** The app Android itself opens the link with, if that is no browser; else a YouTube app; null = none, the browser does it. */
    static String ytPick(String def, List<String> all, List<String> web) {
        Set<String> br = new HashSet<>(Arrays.asList("android")); for (String w : web) br.add(w.substring(0, w.indexOf('/')));
        if (def != null && !br.contains(def.substring(0, def.indexOf('/')))) return def;
        for (String n : YT) for (String c : all) { String p = c.substring(0, c.indexOf('/')).toLowerCase(Locale.ROOT); if (p.contains(n) && !br.contains(p) && !YT_NOT.matcher(p).find()) return c; }
        return null; }
    static String browser() { // the default browser; none set: any browser there is
        List<String> l = handlers("resolve-activity", "https://example.com"); String r = l.isEmpty() ? null : l.get(l.size() - 1); if (r == null || r.startsWith("android/")) { l = handlers("query-activities", "https://example.com"); r = l.isEmpty() ? null : l.get(0); }
        return r == null ? null : r.substring(0, r.indexOf('/')); }
    static void open(String p, String name, Runnable orElse, String... cmd) { // orElse: what to do if it does not open
        ex.execute(() -> {
            String top = ThorGov.visibleTop()[0]; boolean game = top != null && !ThorGov.isHome(top); int d = ThorGov.bottomDisplay(), gameTask = ThorGov.topTaskId;
            if (over != null && gamePkg != null) { openTop(p, name, orElse, null, d, cmd); return; } // a game waits already: the next app or guide goes to the same place
            boolean both = game && !p.equals(top) && ThorGov.usesOtherDisplay(top);
            if (both && d > 0 && !panelShow() || both && d <= 0) { openTop(p, name, orElse, top, d, cmd); return; }
            if (p.equals(top)) { if (Arrays.asList(cmd).contains("android.intent.action.VIEW")) openTop(p, name, orElse, null, 0, cmd); else say(name + " is on the top screen already"); return; } // a guide opens in the browser where it is
            if (d <= 0) { say("The bottom screen is off"); return; }
            if (!both && panelP != null) panelEnd(); // another game now: the screen itself is free
            if (both) d = vd; 
            if (!ThorGov.focusGuard(d, 9000)) { if (both && pkg == null) panelEnd(); say("The bottom screen is busy, try again"); return; }
            if (game && !p.equals(top)) { underPkg = top; underName = ThorGov.gameTitle(top); underTask = gameTask; } else if (!game) underPkg = null;
            String was = pkg; long t0 = System.currentTimeMillis(), away = 0, awayAt = 0; busy = true; toApp = false; pkg = p; shownAt = t0; boolean ok = false;
            try {
                for (int i = 0; i < cmd.length; i++) if (cmd[i].equals("D")) cmd[i] = String.valueOf(d);
                bring(p, d); String[] out = {null}; Thread st = new Thread(() -> out[0] = exec(cmd), "deckstart"); st.start();
                while (System.currentTimeMillis() - t0 < 8000) { // the game gets the controls back every time the start takes them, not only at the end
                    if (game && !ThorGov.paused && !ThorGov.pauseBusy && focusDisp() > 0) { if (awayAt == 0) awayAt = System.currentTimeMillis(); gameFront(gameTask); } else if (awayAt > 0) { away += System.currentTimeMillis() - awayAt; awayAt = 0; }
                    String[] vt = ThorGov.visibleTop(); if (p.equals(vt[1]) && (!both || onDisp(p, d))) { ok = true; break; }
                    if (p.equals(vt[0]) && !p.equals(top)) { movedUp(p); return; }
                    if (out[0] != null && (out[0].contains("Error") || out[0].contains("Exception"))) break;
                    sleep(30);
                }
                if (!ok) { pkg = was; if (both && was == null) panelEnd(); log(name + " did not open: " + String.valueOf(out[0]).trim().replace('\n', ' ')); if (orElse != null) ex.execute(orElse); else ThorGov.note(name + " did not open on the bottom screen"); return; }
                if (!both) ThorGov.hideBlank(name + " on the bottom screen"); // Thor Manager's black activity under it goes
                ThorGov.autoDash = false; ThorGov.dashOn = false; ThorGov.ui.post(ThorGov::removeDash); ThorGov.ui.postDelayed(() -> { if (!ThorGov.dashOn) page = 0; }, 600); ThorGov.ui.post(Deck::handle);
                for (int i = 0; i < 20 && game; i++) { if (focusDisp() > 0 && !ThorGov.paused && !ThorGov.pauseBusy) { if (awayAt == 0) awayAt = System.currentTimeMillis(); gameFront(gameTask); } else if (awayAt > 0) { away += System.currentTimeMillis() - awayAt; awayAt = 0; } sleep(30); }
                log(name + " on the bottom screen" + (both ? ", over the game's own picture," : "") + " after " + (System.currentTimeMillis() - t0 - (game ? 600 : 0)) + " ms" + (game ? ", controls away from the game for " + away + " ms" : ""));
                recent(p); put("now", p);
            } catch (Throwable t) { log("open failed: " + t); if (!ok) { pkg = was; if (both && was == null) panelEnd(); }
            } finally { ThorGov.guardUntil = System.currentTimeMillis() + 700; shownAt = System.currentTimeMillis(); goneAt = 0; busy = false; }
        });
    }
    // ---- games on both screens: the app takes the top screen, the game waits under it
    static volatile String over, gamePkg, gameName; static volatile int gameTask = -1; static volatile long overAt; static int homeN; // over = the app on the top screen
    static void openTop(String p, String name, Runnable orElse, String game, int d, String... cmd) { // on "deck"
        busy = true; String was = over; boolean ok = false; long t0 = System.currentTimeMillis();
        try {
            if (game != null) { gameName = ThorGov.gameTitle(game); gameTask = ThorGov.topTaskId; gamePkg = game; }
            if (ThorGov.paused || ThorGov.wantPause) { ThorGov.requestPause(false, "an app opens over the game"); for (int i = 0; i < 40 && (ThorGov.paused || ThorGov.pauseBusy); i++) sleep(100); } // a frozen game can't answer Android's stop
            if (game != null && d > 0) ThorGov.focusGuard(d, 4000); // its bottom window goes
            for (int i = 0; i < cmd.length; i++) if (cmd[i].equals("D")) cmd[i] = "0";
            over = p; overAt = t0; homeN = 0; String[] out = {null}; Thread st = new Thread(() -> out[0] = exec(cmd), "deckstart"); st.start();
            while (System.currentTimeMillis() - t0 < 8000) { if (p.equals(ThorGov.visibleTop()[0])) { ok = true; if (out[0] != null) break; } else if (out[0] != null && (out[0].contains("Error") || out[0].contains("Exception"))) break; sleep(40); }
            if (!ok) { over = was; if (was == null) forget(); log(name + " did not open on the top screen: " + String.valueOf(out[0]).trim().replace('\n', ' ')); if (orElse != null) ex.execute(orElse); else ThorGov.note(name + " did not open"); return; }
            if (gamePkg == null) over = null; // no game under it: an ordinary app on the top screen
            ThorGov.autoDash = false; // Thor Manager stays: it holds the way back
            recent(p); log(name + " on the top screen after " + (System.currentTimeMillis() - t0) + " ms" + (gamePkg == null ? "" : ", " + gamePkg + " waits under it (task " + gameTask + ")"));
            ThorGov.note(gamePkg == null ? name + " is on the top screen" : name + " opened, " + gameName + " is waiting");
        } catch (Throwable t) { log("open on top failed: " + t); if (!ok) { over = was; if (was == null) forget(); }
        } finally { overAt = System.currentTimeMillis(); ThorGov.guardUntil = System.currentTimeMillis() + 700; busy = false; ThorGov.Dash x = ThorGov.dash; if (x != null) x.kick(); }
    }
    /** Apps made for two screens (PPSSPP Duo, WiiDS, PKForge) start where they are told and then move to the top screen. They run there; a game under them waits. */
    static volatile String underPkg, underName; static volatile int underTask = -1;
    static void movedUp(String p) {
        pkg = null; toApp = false; goneAt = 0; put("now", null); ThorGov.ui.post(Deck::unhandle); if (panelP != null) ex.execute(Deck::panelEnd); recent(p); String g = underPkg; underPkg = null;
        ThorGov.blankFor = null; ThorGov.blankIsActivity = false; ThorGov.blankSince = 0;
        if (g != null) { over = p; gamePkg = g; gameName = underName; gameTask = underTask; overAt = System.currentTimeMillis(); homeN = 0; }
        log(p + " moved itself to the top screen" + (g == null ? "" : ", " + g + " waits under it")); ThorGov.note(ThorGov.appName(p) + " runs on the top screen" + (g == null ? "" : ", " + gameName + " is waiting"));
    }
    static void forget() { over = gamePkg = gameName = null; gameTask = -1; homeN = 0; }
    /** Back to the waiting game; close = the app on top ends too. Thor Manager closes: the game needs its bottom screen. */
    static void backToGame(boolean close) {
        ex.execute(() -> { String g = gamePkg, n = gameName, o = over; if (g == null) return; busy = true;
            try { int[] t = taskOf(g); if (t == null) { say(n + " was closed by Android"); forget(); return; }
                boolean ok = false; long t0 = System.currentTimeMillis(); for (int k = 0; k < 3 && !ok; k++) { gameFront(t[0]); for (int i = 0; i < 30 && !ok; i++) { sleep(50); ok = g.equals(ThorGov.visibleTop()[0]); } }
                if (!ok) { say(n + " did not come back, open it from recent apps"); return; }
                if (close && o != null) { int[] a = taskOf(o); if (a != null) removeTask(a[0]); }
                log("back to " + g + " after " + (System.currentTimeMillis() - t0) + " ms" + (close ? ", " + o + " closed" : "")); forget(); sleep(600); if (ThorGov.dashOn) ThorGov.dashButton(false);
            } catch (Throwable e) { log("back to the game failed: " + e); } finally { busy = false; ThorGov.Dash x = ThorGov.dash; if (x != null) x.kick(); } });
    }
    /** What the top screen shows, about once a second: the game came back another way, or you went home. */
    static void watch(String top, long ms) {
        if (over == null || busy || top == null || ms - overAt < 1500) return;
        if (top.equals(gamePkg)) { log("the game is back"); forget(); } else if (ThorGov.isHome(top)) { if (!ThorGov.BLANK_PKG.equals(top) && ++homeN >= 2) { log("left for the home screen"); forget(); } } else { homeN = 0; if (!top.equals(over)) { log(over + " opened " + top); over = top; } }
    }
    /** close = the app ends; else it only leaves the screen (music plays on). */
    static void hide(boolean close) {
        ex.execute(() -> {
            String p = pkg; if (p == null) return; busy = true;
            try {
                String top = ThorGov.visibleTop()[0]; boolean game = top != null && !ThorGov.isHome(top); int d = appDisp(); int[] t = taskOf(p); boolean pan = panelOn;
                if (d <= 0 || !ThorGov.focusGuard(d, 4000)) { say("The bottom screen is busy, try again"); return; }
                ThorGov.ui.post(Deck::unhandle); toApp = false; put("now", null);
                if (pan) { // the game's own picture is under it. Hidden, the app keeps its display and its sound
                    pkg = null; for (int i = 0; i < 10 && game; i++) { if (focusDisp() != 0) gameFront(ThorGov.topTaskId); else if (i > 2) break; sleep(40); } // the focus leaves before the display does
                    if (!close) { panelOn = false; panelSay('h'); } else { if (t != null) removeTask(t[0]); panelEnd(); } if (ThorGov.dashOn) { ThorGov.dashOn = false; ThorGov.ui.post(ThorGov::removeDash); ThorGov.afterDash(); }
                } else {
                boolean app = game && ThorGov.appTop(top); String show = app ? "bottom_apps" : "bottom_dash"; // under an app the Apps page comes back, ready for the next one
                if (game && ThorGov.on(app ? "bottom_apps" : "bottom_blank") && !ThorGov.keepBottom.contains(top) && !ThorGov.usesBottom(top)) { // back to what a game's bottom screen shows: Thor Manager, or black
                    ThorGov.recovered.remove(top); ThorGov.dashHidden = null; ThorGov.blankIsActivity = false; ThorGov.blankFor = top;
                    if (ThorGov.on(show) && !ThorGov.dashOn) ThorGov.autoShow(app); else if (ThorGov.dashOn) { ThorGov.autoDash = ThorGov.on(show); ThorGov.autoApps = app; }
                    ThorGov.showBlankAsync(true); for (int i = 0; i < 25 && !ThorGov.blankIsActivity; i++) sleep(100);
                    if (close && t != null) removeTask(t[0]);
                } else { if (t != null) { if (close) removeTask(t[0]); else order(t[0], false); } if (game) { sleep(120); if (focusDisp() > 0) back(); } } }
                pkg = null; log(ThorGov.appName(p) + (close ? " closed" : " hidden"));
            } catch (Throwable e) { log("hide failed: " + e); pkg = null;
            } finally { ThorGov.guardUntil = Math.max(ThorGov.guardUntil, System.currentTimeMillis() + 700); busy = false; Object x = ThorGov.dash; if (x != null) ThorGov.dash.kick(); }
        });
    }
    static void removeTask(int id) throws Exception { ThorGov.atm.getClass().getMethod("removeTask", int.class).invoke(ThorGov.atm, id); }
    /** The AYN button's press also sends HOME to the bottom screen: our app comes back in front, under Thor Manager. */
    static void raise() {
        shownAt = System.currentTimeMillis();
        ex.execute(() -> { String p = pkg; if (p == null || panelOn) return; int d = ThorGov.bottomDisplay(); if (d <= 0) return;
            for (int i = 0; i < 8; i++) { sleep(120); if (!p.equals(ThorGov.visibleTop()[1])) { int[] t = taskOf(p); if (t == null || t[1] != d || !ThorGov.focusGuard(d, 2000)) return; try { order(t[0], true); } catch (Throwable e) { log("raise: " + e); return; } log(ThorGov.appName(p) + " back in front"); sleep(150); if (holdsFocus() && focusDisp() > 0) back(); shownAt = System.currentTimeMillis(); return; } } });
    }
    static void manager(int pg) { nextPage = pg; if (ThorGov.dashOn && ThorGov.dash != null) { page = pg; pageOpened(); ThorGov.dash.kick(); return; } ThorGov.autoDash = false; ThorGov.dashOn = true; ThorGov.ui.post(ThorGov::showDash); }
    static void keysToApp(boolean on) { // the gamepad for the app (menus, a video's controls), or back to the game
        toApp = on; int[] t = pkg == null ? null : taskOf(pkg); int d = appDisp(); fx.execute(() -> { if (on && t != null && d > 0 && t[1] == d) { appFocus(t[0]); sleep(150); if (focusDisp() != d) poke(d); } else if (!on) back(); });
        log(on ? "gamepad controls the app" : "gamepad controls the game"); }
    /** Android moves the controls to a display that is touched: a touch taken back at once, so nothing is pressed. setFocusedTask doesn't do it for the panel. */
    static void poke(int d) {
        try { Class<?> me = Class.forName("android.view.MotionEvent"); Object im = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null); long n = android.os.SystemClock.uptimeMillis();
            for (int a : new int[]{0, 3}) { Object e = me.getMethod("obtain", long.class, long.class, int.class, float.class, float.class, int.class).invoke(null, n, n, a, 2f, 2f, 0); me.getMethod("setSource", int.class).invoke(e, 0x1002); me.getMethod("setDisplayId", int.class).invoke(e, d);
                im.getClass().getMethod("injectInputEvent", Class.forName("android.view.InputEvent"), int.class).invoke(im, e, 2); } } catch (Throwable t) { log("poke: " + (t.getCause() != null ? t.getCause() : t)); }
    }
    static void goBack() { int d = appDisp(); if (d > 0) fx.execute(() -> { exec("input", "-d", String.valueOf(d), "keyevent", "4"); ThorGov.focusGuard(d, 900); }); } // the guard: Back can end the app

    static boolean looked; static long focAt;
    /** From the governor's bottom screen logic, about once a second: true = our app has the bottom screen, nothing else may touch it. */
    static boolean holds(String bot, boolean screen, long ms) {
        if (!looked) { looked = true; String n = prop().getProperty("now"); if (n != null && n.equals(bot)) { pkg = n; shownAt = ms; ThorGov.ui.post(Deck::handle); log("still on the bottom screen: " + n); } else if (n != null) put("now", null); }
        String p = pkg; if (p == null) return false; if (busy || !screen || ms - shownAt < 2500) return true;
        if (p.equals(bot) || bot != null && !ThorGov.isHome(bot) && taskOf(p, bot) != null) { goneAt = 0; if (handle == null && !ThorGov.dashOn) ThorGov.ui.post(Deck::handle);
            if (holdsFocus() && ms - touchedAt > 1300 && ms - focAt > 1900) { focAt = ms; fx.execute(() -> { if (holdsFocus() && focusDisp() > 0) { back(); log("controls back to the game"); } }); } return true; }
        if (p.equals(ThorGov.vis[0])) { movedUp(p); return false; }
        if (bot != null && !ThorGov.isHome(bot) && !ThorGov.BLANK_PKG.equals(bot) && !bot.equals("android")) { pkg = bot; put("now", bot); goneAt = 0; log(p + " opened " + bot); return true; } // a link opened another app
        if (goneAt == 0) { goneAt = ms; return true; } if (ms - goneAt < 900) return true;
        if (panelOn) ex.execute(Deck::panelEnd);
        pkg = null; toApp = false; goneAt = 0; put("now", null); ThorGov.blankFor = null; ThorGov.blankIsActivity = false; ThorGov.blankSince = 0; ThorGov.ui.post(Deck::unhandle); log(ThorGov.appName(p) + " left the bottom screen");
        if (gameOnTop()) fx.execute(() -> { if (focusDisp() > 0) back(); }); return false;
    }

    // ---------------- the handle on the bottom screen: a small grip; a tap opens the bar
    static Handle handle; static WindowManager hwm; static WindowManager.LayoutParams hlp; static int hw, hh;
    static void handle() {
        if (handle != null || pkg == null) return;
        try {
            ThorGov.fonts(); Object[] bw = ThorGov.bottomWin(); if (bw == null) return; hw = (Integer) bw[2]; hh = (Integer) bw[3]; Handle v = new Handle((android.content.Context) bw[0]);
            hlp = new WindowManager.LayoutParams(10, 10, 2024, 8 | 0x20 | 0x40000 | 256 | 512 | 0x01000000, -3); // not focusable, told about touches beside it
            hlp.gravity = 48 | 3; hlp.setTitle("ThorDeck"); ThorGov.hwAccel(hlp); v.place(); hwm = (WindowManager) bw[1]; hwm.addView(v, hlp); handle = v;
        } catch (Throwable t) { log("handle failed: " + t); }
    }
    static void unhandle() { Handle v = handle; handle = null; if (v != null) { ThorGov.ui.removeCallbacks(v.shut); try { hwm.removeView(v); } catch (Throwable t) { } } }
    static void kb(boolean up) { if (panelOn) ex.execute(() -> { if (panelP != null) panelSay(up ? 'k' : 'b'); }); ThorGov.ui.post(() -> { Handle v = handle; if (v != null) { if (up) v.set(false); v.setVisibility(up ? 4 : 0); } }); }
    static class Handle extends View {
        static final String[] T = {"Manager", "Apps", "Guide", "Back", "", "Hide", "Close"}; static final char[] K = {'m', 'a', 'g', 'b', 'k', 'h', 'x'};
        final android.graphics.Paint p = new android.graphics.Paint(); final android.graphics.Path path = new android.graphics.Path(); boolean open; int down = -1; float dy, y0; boolean moved; final float s;
        final Runnable shut = () -> set(false);
        Handle(android.content.Context c) { super(c); s = Math.min(hw / 1240f, hh / 1080f); p.setAntiAlias(true);
            setOnTouchListener((v, e) -> { int a = e.getActionMasked();
                if (a == 4) { touched(); if (open) set(false); return false; } // beside us: on the app
                if (!open) { // drag up and down, tap = the bar
                    if (a == 0) { dy = e.getRawY(); y0 = hlp.y; moved = false; down = 0; invalidate(); }
                    else if (a == 2) { float m = e.getRawY() - dy; if (Math.abs(m) > 14 * s) moved = true; if (moved) { hlp.y = Math.round(Math.max(0, Math.min(hh - hlp.height, y0 + m))); hwm.updateViewLayout(this, hlp); } }
                    else if (a == 1) { down = -1; if (moved) { int y = hlp.y; ex.execute(() -> put("handle", String.valueOf(y))); invalidate(); } else set(true); }
                    else if (a == 3) { down = -1; invalidate(); }
                    return true; }
                int i = (int) ((e.getX() - 14 * s) / ((getWidth() - 28 * s) / T.length)); i = Math.max(0, Math.min(T.length - 1, i));
                if (a == 0) { down = i; ThorGov.ui.removeCallbacks(shut); invalidate(); }
                else if (a == 1) { int d = down; down = -1; invalidate(); ThorGov.ui.postDelayed(shut, 5000); if (d == i && e.getY() > -20 * s) act(i); }
                else if (a == 3) { down = -1; ThorGov.ui.postDelayed(shut, 5000); invalidate(); }
                return true; }); }
        void act(int i) { ThorGov.Dash.tick(ThorGov.ctx); if (i < 3) { set(false); manager(i); } else if (i == 3) goBack(); else if (i == 4) keysToApp(!toApp); else { set(false); hide(i == 6); } }
        void place() { hlp.x = open ? 0 : hw - Math.round(46 * s); hlp.width = open ? hw : Math.round(46 * s); hlp.height = Math.round((open ? 128 : 170) * s);
            hlp.y = open ? hh - hlp.height : (int) Math.max(0, Math.min(hh - hlp.height, ThorGov.num(prop().getProperty("handle"), Math.round(300 * s)))); }
        void set(boolean o) { if (o == open || handle != this) return; open = o; place(); try { hwm.updateViewLayout(this, hlp); } catch (Throwable t) { } invalidate(); ThorGov.ui.removeCallbacks(shut); if (o) ThorGov.ui.postDelayed(shut, 5000); }
        void rr(android.graphics.Canvas c, float l, float t, float r, float b, float rad, int col) { p.setColor(col); c.drawRoundRect(l, t, r, b, rad, rad, p); }
        @Override protected void onDraw(android.graphics.Canvas c) {
            float W = getWidth(), H = getHeight();
            if (!open) { float w = (down == 0 ? 14 : 10) * s, r = W - 8 * s; rr(c, r - w - 2 * s, 28 * s, r + 2 * s, H - 28 * s, 9 * s, 0x90000000); rr(c, r - w, 30 * s, r, H - 30 * s, 7 * s, toApp ? ThorGov.Dash.ORANGE : ThorGov.Dash.ACC & 0xFFFFFF | 0xD0000000); return; }
            rr(c, 8 * s, 4 * s, W - 8 * s, H - 8 * s, 26 * s, 0xF4101011); float w = (W - 28 * s) / T.length;
            for (int i = 0; i < T.length; i++) { float l = 14 * s + i * w, cx = l + w / 2; boolean lit = i == 4 && toApp;
                rr(c, l + 5 * s, 12 * s, l + w - 5 * s, H - 16 * s, 20 * s, lit ? ThorGov.Dash.ACC : down == i ? ThorGov.Dash.S3 : ThorGov.Dash.S2); int col = lit ? ThorGov.Dash.INK : i == 6 ? 0xFFFF7A70 : ThorGov.Dash.WHITE;
                icon(c, p, path, K[i], cx, 44 * s, 30 * s, col); String t = i == 4 ? (toApp ? "Pad: app" : gameOnTop() ? "Pad: game" : "Pad: app") : T[i];
                p.setTypeface(ThorGov.Dash.R7); p.setTextSize(21 * s); p.setColor(col); c.drawText(t, cx - p.measureText(t) / 2, 90 * s, p); }
        }
    }
    /** One icon set for the bar and Thor Manager: m manager, a apps, g guide, b back, k gamepad, h hide, x close, v video, s search, d delete. */
    static void icon(android.graphics.Canvas c, android.graphics.Paint p, android.graphics.Path q, char k, float x, float y, float w, int col) {
        float h = w / 2, t = Math.max(2, w * 0.1f); p.setColor(col); p.setShader(null); p.setStyle(android.graphics.Paint.Style.FILL);
        if (k == 'a') { float g = h * 0.14f; for (int i = 0; i < 4; i++) { float l = i % 2 == 0 ? x - h * 0.85f : x + g, u = i < 2 ? y - h * 0.85f : y + g, z = h * 0.85f - g; c.drawRoundRect(l, u, l + z, u + z, z * 0.3f, z * 0.3f, p); } return; }
        if (k == 'v') { q.reset(); q.moveTo(x - h * 0.5f, y - h * 0.75f); q.lineTo(x + h * 0.8f, y); q.lineTo(x - h * 0.5f, y + h * 0.75f); q.close(); c.drawPath(q, p); return; }
        p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(t); q.reset();
        if (k == 'm') { c.drawRoundRect(x - h * 0.9f, y - h * 0.75f, x + h * 0.9f, y + h * 0.75f, t * 1.6f, t * 1.6f, p); q.moveTo(x - h * 0.55f, y + h * 0.2f); q.lineTo(x - h * 0.15f, y - h * 0.25f); q.lineTo(x + h * 0.15f, y + h * 0.1f); q.lineTo(x + h * 0.55f, y - h * 0.35f); }
        else if (k == 'g') { q.moveTo(x, y - h * 0.5f); q.lineTo(x - h * 0.9f, y - h * 0.75f); q.lineTo(x - h * 0.9f, y + h * 0.55f); q.lineTo(x, y + h * 0.8f); q.lineTo(x + h * 0.9f, y + h * 0.55f); q.lineTo(x + h * 0.9f, y - h * 0.75f); q.lineTo(x, y - h * 0.5f); q.lineTo(x, y + h * 0.8f); }
        else if (k == 'b') { q.moveTo(x + h * 0.35f, y - h * 0.75f); q.lineTo(x - h * 0.4f, y); q.lineTo(x + h * 0.35f, y + h * 0.75f); }
        else if (k == 'k') { c.drawRoundRect(x - h, y - h * 0.6f, x + h, y + h * 0.6f, h * 0.55f, h * 0.55f, p); q.moveTo(x - h * 0.7f, y); q.lineTo(x - h * 0.2f, y); q.moveTo(x - h * 0.45f, y - h * 0.25f); q.lineTo(x - h * 0.45f, y + h * 0.25f); c.drawCircle(x + h * 0.45f, y, h * 0.14f, p); }
        else if (k == 'h') { q.moveTo(x - h * 0.7f, y - h * 0.35f); q.lineTo(x, y + h * 0.3f); q.lineTo(x + h * 0.7f, y - h * 0.35f); }
        else if (k == 'x') { q.moveTo(x - h * 0.6f, y - h * 0.6f); q.lineTo(x + h * 0.6f, y + h * 0.6f); q.moveTo(x + h * 0.6f, y - h * 0.6f); q.lineTo(x - h * 0.6f, y + h * 0.6f); }
        else if (k == 's') { c.drawCircle(x - h * 0.15f, y - h * 0.15f, h * 0.6f, p); q.moveTo(x + h * 0.3f, y + h * 0.3f); q.lineTo(x + h * 0.85f, y + h * 0.85f); }
        else if (k == 'd') { q.moveTo(x - h, y); q.lineTo(x - h * 0.4f, y - h * 0.6f); q.lineTo(x + h, y - h * 0.6f); q.lineTo(x + h, y + h * 0.6f); q.lineTo(x - h * 0.4f, y + h * 0.6f); q.close(); }
        c.drawPath(q, p); p.setStyle(android.graphics.Paint.Style.FILL);
    }

    // ---------------- installed apps
    static class App { String pkg, cls, label; android.graphics.Bitmap icon; }
    static volatile List<App> apps = new ArrayList<>(); static volatile long appsAt, appsKey; static volatile boolean appsBusy;
    static void loadApps() {
        long key = new File("/data/app").lastModified(); if (appsBusy || !apps.isEmpty() && key == appsKey) return; appsBusy = true;
        new Thread(() -> { try { long t0 = System.currentTimeMillis(); ThorGov.appCtx();
            Object pm = ThorGov.ctx.getClass().getMethod("getPackageManager").invoke(ThorGov.ctx); Class<?> in = Class.forName("android.content.Intent"); Object it = in.getConstructor(String.class).newInstance("android.intent.action.MAIN"); in.getMethod("addCategory", String.class).invoke(it, "android.intent.category.LAUNCHER");
            int bad = 0; List<App> l = new ArrayList<>(); Class<?> pmc = Class.forName("android.content.pm.PackageManager");
            for (Object ri : (List<?>) pmc.getMethod("queryIntentActivities", in, int.class).invoke(pm, it, 0)) { Object ai = ri.getClass().getField("activityInfo").get(ri); App a = new App(); a.pkg = (String) ai.getClass().getField("packageName").get(ai); a.cls = (String) ai.getClass().getField("name").get(ai);
                if (a.pkg.equals(ThorGov.BLANK_PKG) || ThorGov.isHome(a.pkg)) continue; // Thor Tuner's own package is the black screen's too
                a.label = String.valueOf(ri.getClass().getMethod("loadLabel", pmc).invoke(ri, pm)).trim(); try { a.icon = bmp(icon(pm, pmc, ai), 112); } catch (Throwable t) { if (bad++ == 0 && !String.valueOf(t.getCause()).contains("#0x0")) { String w = ""; for (Throwable x = t; x != null; x = x.getCause()) w += " < " + x; log("icon of " + a.label + ":" + w); } } l.add(a); }
            java.text.Collator co = java.text.Collator.getInstance(); Collections.sort(l, (a, b) -> co.compare(a.label, b.label)); apps = l; appsKey = System.currentTimeMillis() - key > 10000 ? key : 0; /* an install in progress: look again */ log(l.size() + " apps read in " + (System.currentTimeMillis() - t0) + " ms");
        } catch (Throwable t) { log("app list failed: " + t); } finally { appsBusy = false; ThorGov.Dash d = ThorGov.dash; if (d != null) d.kick(); } }, "applist").start();
    }
    static Object icon(Object pm, Class<?> pmc, Object ai) throws Exception { // the system context can't load drawables here (no Application): read it from the app's own resources, as standby does
        Object app = ai.getClass().getField("applicationInfo").get(ai); Object res = pmc.getMethod("getResourcesForApplication", Class.forName("android.content.pm.ApplicationInfo")).invoke(pm, app); int id = (Integer) ai.getClass().getMethod("getIconResource").invoke(ai); if (id == 0) id = app.getClass().getField("icon").getInt(app);
        return res.getClass().getMethod("getDrawableForDensity", int.class, int.class, Class.forName("android.content.res.Resources$Theme")).invoke(res, id, 480, null); }
    static android.graphics.Bitmap bmp(Object dr, int px) throws Exception { Class<?> k = Class.forName("android.graphics.drawable.Drawable"); android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888);
        k.getMethod("setBounds", int.class, int.class, int.class, int.class).invoke(dr, 0, 0, px, px); k.getMethod("draw", android.graphics.Canvas.class).invoke(dr, new android.graphics.Canvas(b)); return b; }
    static void recent(String p) { List<String> l = new ArrayList<>(Arrays.asList(prop().getProperty("recent", "").split(","))); l.remove(""); l.remove(p); l.add(0, p); while (l.size() > 5) l.remove(5); put("recent", String.join(",", l)); }
    /** Names that hold every typed word; a word start counts first. */
    static List<App> find(List<App> all, String q, String recent) {
        List<App> r = new ArrayList<>(); String[] w = q.toLowerCase(Locale.ROOT).trim().split("\\s+");
        if (q.trim().isEmpty()) { for (String p : recent.split(",")) for (App a : all) if (a.pkg.equals(p)) { r.add(a); break; } for (App a : all) if (!r.contains(a)) r.add(a); return r; }
        for (int pass = 0; pass < 2; pass++) for (App a : all) { String n = " " + a.label.toLowerCase(Locale.ROOT); boolean start = true, in = true; for (String x : w) { start &= n.contains(" " + x); in &= n.contains(x); } if ((pass == 0 ? start : in && !start)) r.add(a); }
        return r;
    }

    // ---------------- guides
    static class Hit { String title, url, src; boolean video; Hit(String t, String u, String s, boolean v) { title = t; url = u; src = s; video = v; } }
    static volatile List<Hit> hits = new ArrayList<>(); static volatile String guideFor = ""; static volatile int guideBusy; static final Map<String, List<Hit>> cache = new LinkedHashMap<String, List<Hit>>(16, 0.75f, true) { protected boolean removeEldestEntry(Map.Entry<String, List<Hit>> e) { return size() > 12; } };
    static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    static String get(String url) { return exec("curl", "-s", "-L", "-m", "12", "--proto", "=https", "--proto-redir", "=https", "--max-filesize", "4000000", "-A", UA, "-H", "Accept-Language: en", url); }
    static String enc(String s) { try { return java.net.URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return ""; } }
    static String text(String h) { String t = h.replaceAll("<[^>]*>", ""); Matcher m = Pattern.compile("&#(x?)([0-9a-fA-F]+);").matcher(t); StringBuffer b = new StringBuffer();
        while (m.find()) { String r = "?"; try { r = new String(Character.toChars(Integer.parseInt(m.group(2), m.group(1).isEmpty() ? 10 : 16))); } catch (Exception e) { } m.appendReplacement(b, Matcher.quoteReplacement(r)); } m.appendTail(b);
        return b.toString().replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&").replaceAll("\\s+", " ").trim(); }
    static String host(String u) { Matcher m = Pattern.compile("^https?://(?:www\\.|m\\.)?([^/:?#]+)").matcher(u); return m.find() ? m.group(1) : ""; }
    static final Pattern STEAM = Pattern.compile("href=\"(https://steamcommunity\\.com/sharedfiles/filedetails/\\?id=\\d+)[^\"]*\"(.*?)workshopItemTitle[^>]*>(.*?)</div>", Pattern.DOTALL);
    /** MediaWiki's opensearch: ["zelda",["Title"],[""],["https://..."]] -> the page with exactly this name. */
    static Hit parseWiki(String json, String game) { Matcher m = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json); List<String> l = new ArrayList<>(); while (m.find()) l.add(m.group(1).replace("\\/", "/")); String u = null, t = null;
        for (String x : l) { if (x.startsWith("https://strategywiki.org/wiki/") && t != null && norm(x.substring(30)).equals(norm(t))) { u = x; break; } } if (u == null) for (String x : l) if (norm(x).equals(norm(game)) && x != l.get(0)) t = x;
        if (t != null && u == null) for (String x : l) if (x.startsWith("https://strategywiki.org/wiki/") && norm(x.substring(30)).equals(norm(t))) u = x; return u == null ? null : new Hit(t + " walkthrough", u, "StrategyWiki", false); }
    static String ddg(String q) { return "https://duckduckgo.com/?q=" + enc(q); }
    /** Searches the browser opens itself. "!ducky" is DuckDuckGo's own way to go straight to the first result. */
    static List<Hit> ready(String game, String extra) {
        List<Hit> r = new ArrayList<>(); String g = game.trim(), x = extra.trim(), q = (g + " " + x).trim(); if (q.isEmpty()) return r; boolean all = x.isEmpty();
        r.add(new Hit(all ? "Best walkthrough" : "Best guide: " + x, ddg("!ducky " + q + (all ? " walkthrough" : " guide")), "Opens the top result", false));
        r.add(new Hit("IGN guide", ddg("!ducky " + q + " guide site:ign.com/wikis"), "ign.com", false)); r.add(new Hit("GameFAQs", all ? "https://gamefaqs.gamespot.com/search?game=" + enc(g) : ddg("!ducky " + q + " site:gamefaqs.gamespot.com"), "Text walkthroughs, cheats and questions", false));
        r.add(new Hit("Wiki", ddg("!ducky " + q + " wiki"), "Items, characters and maps", false));
        String[][] v = all ? new String[][]{{"Full walkthrough", "walkthrough"}, {"Tips for beginners", "beginner tips"}, {"Boss fights", "all bosses"}, {"100 % and collectibles", "100% collectibles guide"}} : new String[][]{{x, "guide"}, {x + ", no commentary", "no commentary"}};
        for (String[] y : v) r.add(new Hit(y[0], "https://m.youtube.com/results?search_query=" + enc(q + " " + y[1]), "YouTube", true)); return r;
    }
    static List<Hit> parseSteam(String html) { List<Hit> r = new ArrayList<>(); Set<String> seen = new HashSet<>(); Matcher m = STEAM.matcher(html); while (m.find() && r.size() < 8) { String t = text(m.group(3)); if (!t.isEmpty() && seen.add(m.group(1))) r.add(new Hit(t, m.group(1), "Steam guides", false)); } return r; }
    static String norm(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", ""); }
    static String steamId(String json, String title) { Matcher m = Pattern.compile("\"appid\":\"(\\d+)\",\"name\":\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json); while (m.find()) if (norm(m.group(2).replaceAll("\\\\u[0-9a-fA-F]{4}", "")).equals(norm(title))) return m.group(1); return null; }
    /** game = a game's name, extra = what the user typed after it ("" = the whole walkthrough). */
    static void guide(String game, String extra) {
        String k = (game + "\t" + extra).trim(); if (k.isEmpty()) { hits = new ArrayList<>(); guideFor = ""; return; }
        synchronized (cache) { List<Hit> c = cache.get(k); if (c != null) { guideFor = k; hits = c; return; } } if (k.equals(guideFor) && guideBusy > 0) return;
        List<Hit> rd = ready(game, extra); guideFor = k; hits = rd; if (!extra.isEmpty() || game.isEmpty()) return; // ready at once; Steam's and StrategyWiki's own pages for this game follow
        guideBusy = 2; long t0 = System.currentTimeMillis(); List<Hit> found = new ArrayList<>();
        java.util.function.Consumer<List<Hit>> done = l -> { synchronized (found) { found.addAll(l); if (!k.equals(guideFor)) return; List<Hit> a = new ArrayList<>(); a.add(rd.get(0)); a.addAll(found); a.addAll(rd.subList(1, rd.size())); hits = a;
            if (--guideBusy == 0) { if (!found.isEmpty()) synchronized (cache) { cache.put(k, a); } log("guides: " + found.size() + " found in " + (System.currentTimeMillis() - t0) + " ms"); } } ThorGov.Dash d = ThorGov.dash; if (d != null) d.kick(); };
        net.execute(() -> { List<Hit> l = new ArrayList<>(); try { String id = steamId(get("https://steamcommunity.com/actions/SearchApps/" + enc(game).replace("+", "%20")), game); if (id != null) l = parseSteam(get("https://steamcommunity.com/app/" + id + "/guides/?browsefilter=toprated&p=1&requiredtags%5B%5D=English")); } catch (Throwable t) { log("steam guides: " + t); } done.accept(l); });
        net.execute(() -> { List<Hit> l = new ArrayList<>(); try { Hit h = parseWiki(get("https://strategywiki.org/w/api.php?action=opensearch&format=json&limit=8&search=" + enc(game)), game); if (h != null) l.add(h); } catch (Throwable t) { log("strategywiki: " + t); } done.accept(l); });
    }
    static String last(String game) { return game.isEmpty() ? null : prop().getProperty((videos ? "video." : "guide.") + norm(game)); } // "url\ttitle", written and videos apart
    static void openHit(Hit h) { String g = game(); if (!g.isEmpty()) put((h.video ? "video." : "guide.") + norm(g), h.url + "\t" + h.title); openUrl(h.url); }
    static String game() { if (gamePkg != null && gameName != null) return gameName; String p = ThorGov.sPkg != null ? ThorGov.sPkg : ThorGov.vis[0]; return p == null || ThorGov.isHome(p) ? "" : ThorGov.gameTitle(p); }

    // ---------------- the two pages in Thor Manager. Touch ids: 350/351 tool row, 1000+ apps, 1100+ guides, 1200+ keys, 1300+ buttons
    static String query = ""; static boolean keys, videos; static float scroll, maxScroll, grabY, grabS, vel, lastY; static long lastT, pageAt; static boolean dragging; static List<App> shown = new ArrayList<>(); static List<Hit> list = new ArrayList<>(); static String guideGame = "";
    static void pageOpened() { query = ""; keys = false; scroll = vel = 0; pageAt = System.currentTimeMillis(); if (page == 1) loadApps(); else if (page == 2) { guideGame = game(); guide(guideGame, ""); keys = guideGame.isEmpty(); } }
    static void tool(ThorGov.Dash d, int id) { page = id - 349; pageOpened(); d.kick(); }
    static void press(ThorGov.Dash d, int b) {
        if (b == 350 || b == 351) tool(d, b);
        else if (b >= 1000 && b < 1100) { if (b - 1000 < shown.size()) { App a = shown.get(b - 1000); ThorGov.note("Opening " + a.label); openApp(a); } }
        else if (b >= 1100 && b < 1200) { if (b - 1100 < list.size()) { Hit h = list.get(b - 1100); openHit(h); } }
        else if (b >= 1200 && b < 1300) { if (query.length() < 40) query += Character.toLowerCase((char) (b - 1200)); scroll = 0; }
        else if (b == 1300) { page = 0; }
        else if (b == 1301) { keys = !keys; }
        else if (b == 1302) { if (!query.isEmpty()) query = query.substring(0, query.length() - 1); scroll = 0; }
        else if (b == 1303) { if (!query.isEmpty() && !query.endsWith(" ")) query += " "; }
        else if (b == 1304) { query = ""; scroll = 0; if (page == 2) guide(guideGame, ""); }
        else if (b == 1305) { keys = false; if (page == 2) { scroll = 0; guide(guideGame, query.trim()); } else if (!shown.isEmpty() && !query.trim().isEmpty()) press(d, 1000); }
        else if (b == 1306 && over != null) backToGame(false); else if (b == 1308 && over != null) backToGame(true);
        else if (b == 1306) { ThorGov.dashOn = false; ThorGov.ui.post(ThorGov::removeDash); page = 0; } // the app is right under Thor Manager
        else if (b == 1307) { hide(false); page = 0; } else if (b == 1308) { hide(true); page = 0; }
        else if (b == 1310 || b == 1311) { videos = b == 1311; scroll = 0; }
        else if (b == 1312) { String l = last(guideGame); if (l != null) { openUrl(l.split("\t")[0]); } }
        else if (b == 1313) { String q = enc((guideGame + " " + (query.trim().isEmpty() ? "walkthrough" : query.trim())).trim()); openUrl(videos ? "https://m.youtube.com/results?search_query=" + q : "https://duckduckgo.com/?q=" + q); }
        else if (b == 1314 || b == 1315) { page = b - 1313; pageOpened(); }
        d.kick();
    }
    static boolean touch(ThorGov.Dash d, android.view.MotionEvent e, int a, int b) { // taps, and the list follows the finger
        float y = e.getY(); long t = System.currentTimeMillis();
        if (a == 0) { d.pressed = b; grabY = lastY = y; grabS = scroll; vel = 0; lastT = t; dragging = false; }
        else if (a == 2) { if (!dragging && Math.abs(y - grabY) > 16 * d.s && maxScroll > 0) { dragging = true; d.pressed = -1; grabY = y; } if (dragging) { scroll = Math.max(0, Math.min(maxScroll, grabS - (y - grabY))); if (t > lastT) { vel = 0.6f * vel + 0.4f * (lastY - y) / (t - lastT); lastY = y; lastT = t; } } }
        else if (a == 1) { if (!dragging && b >= 0 && b == d.pressed) d.press(b); if (dragging && t - lastT > 80) vel = 0; dragging = false; d.pressed = -1; lastT = t; }
        else if (a == 3) { dragging = false; d.pressed = -1; vel = 0; }
        d.kick(); return true;
    }
    static void draw(ThorGov.Dash d, android.graphics.Canvas c, float W, float H, long ms) {
        final float s = d.s, L = 36 * s, R = W - 36 * s; final int WHITE = ThorGov.Dash.WHITE, DIM = ThorGov.Dash.DIM, MUTE = ThorGov.Dash.MUTE; c.drawColor(0xFF000000);
        if (!dragging && Math.abs(vel) > 0.05f) { float dt = Math.min(40, Math.max(1, ms - lastT)); lastT = ms; scroll = Math.max(0, Math.min(maxScroll, scroll + vel * dt)); vel *= (float) Math.exp(-dt / 260f); if (scroll <= 0 || scroll >= maxScroll) vel = 0; d.animUntil = Math.max(d.animUntil, ms + 60); }
        float k = Math.min(1, (ms - pageAt) / 240f), in = 1 - (1 - k) * (1 - k) * (1 - k); if (k < 1) d.animUntil = Math.max(d.animUntil, ms + 60); int sc = c.save(); if (k < 1) { c.saveLayerAlpha(0, 0, W, H, (int) (255 * in)); c.translate(0, (1 - in) * 36 * s); }
        // header: back, title, the other page, clock
        round(d, c, 1300, L, 18 * s, L + 72 * s, 82 * s); icon(c, d.p, d.path, 'b', L + 34 * s, 50 * s, 28 * s, WHITE); d.reg(0, 0, L + 96 * s, 96 * s, 1300);
        float cl = d.chip(c, R, 50 * s, "", ThorGov.clockText(ThorGov.now()), WHITE, 21);
        String o = page == 1 ? "Guide" : "Apps"; float ow = d.tw(o, 22, d.R7) + 76 * s, ol = cl - 12 * s - ow; round(d, c, page == 1 ? 1315 : 1314, ol, 22 * s, ol + ow, 78 * s); icon(c, d.p, d.path, page == 1 ? 'g' : 'a', ol + 32 * s, 50 * s, 24 * s, WHITE); d.tx(c, o, ol + 54 * s, 58 * s, 22, WHITE, d.R7); d.reg(ol, 10 * s, ol + ow, 90 * s, page == 1 ? 1315 : 1314);
        String t = page == 1 ? "Apps" : guideGame.isEmpty() ? "Guide" : guideGame; t = d.fit(t, 34, d.R7, ol - L - 120 * s); d.tx(c, t, L + 92 * s, 62 * s, 34, WHITE, d.R7);
        float y = 104 * s; final boolean up = over != null; String p = up ? over : pkg;
        if (p != null) { // what is on the bottom screen now
            d.panel(c, L, y, R, y + 92 * s, 24); float bx = R - 14 * s; for (int i = 2; i >= 0; i--) { if (up && i == 1) continue; String n = i == 0 ? (up ? "Back to game" : "Show") : i == 1 ? "Hide" : "Close"; float w = (up && i == 0 ? 210 : 128) * s, l = bx - w; int id = 1306 + i;
                d.pushPress(c, id, l, y + 14 * s, bx, y + 78 * s); if (i == 0) d.sheen(c, l, y + 14 * s, bx, y + 78 * s, 18); else d.raised(c, l, y + 14 * s, bx, y + 78 * s, 18, d.pressed == id); d.tx(c, n, (l + bx) / 2 - d.tw(n, 24, d.R7) / 2, y + 55 * s, 24, i == 0 ? ThorGov.Dash.INK : i == 2 ? 0xFFFF7A70 : WHITE, d.R7); c.restore(); d.reg(l, y, bx, y + 92 * s, id); bx = l - 10 * s; }
            String n = ThorGov.appName(p); d.tx(c, d.fit(n, 26, d.R7, bx - L - 40 * s), L + 24 * s, y + 43 * s, 26, WHITE, d.R7); d.tx(c, up ? d.fit("Top screen, " + gameName + " is waiting", 20, d.R4, bx - L - 40 * s) : "On the bottom screen", L + 24 * s, y + 72 * s, 20, DIM, d.R4); y += 106 * s; }
        // search field
        float kT = keys ? H - 372 * s : H - 20 * s, fr = R; String hint = page == 1 ? "Search apps" : guideGame.isEmpty() ? "Type a game's name" : "Search in guides: a boss, a level, an item";
        if (page == 2 && !(guideGame.isEmpty() && query.isEmpty())) { String[] n = {"Written", "Videos"}; for (int i = 1; i >= 0; i--) { float w = d.tw(n[i], 24, d.R7) + 44 * s, l = fr - w; boolean on = videos == (i == 1); if (on) d.sheen(c, l, y, fr, y + 66 * s, 20); else d.raised(c, l, y, fr, y + 66 * s, 20, d.pressed == 1310 + i); d.tx(c, n[i], l + 22 * s, y + 42 * s, 24, on ? ThorGov.Dash.INK : WHITE, d.R7); d.reg(l, y, fr, y + 66 * s, 1310 + i); fr = l - 10 * s; } }
        d.rr(c, L, y, fr, y + 66 * s, 20, ThorGov.Dash.S2, 0); icon(c, d.p, d.path, 's', L + 34 * s, y + 33 * s, 26 * s, keys ? WHITE : DIM); d.reg(L, y, fr, y + 66 * s, 1301);
        float qx = L + 62 * s; if (query.isEmpty()) d.tx(c, d.fit(hint, 25, d.R4, fr - qx - 20 * s), qx + (keys ? 8 * s : 0), y + 42 * s, 25, MUTE, d.R4); else { String q = query; float w = d.tx(c, q, qx, y + 42 * s, 25, WHITE, d.R6); qx += w + 2 * s; icon(c, d.p, d.path, 'x', fr - 34 * s, y + 33 * s, 20 * s, DIM); d.reg(fr - 70 * s, y, fr, y + 66 * s, 1304); top(d); }
        if (keys && ms / 500 % 2 == 0) { d.p.setColor(WHITE); c.drawRect(qx + 2 * s, y + 18 * s, qx + 5 * s, y + 48 * s, d.p); }
        y += 82 * s; float top = y; c.save(); c.clipRect(0, top, W, kT);
        if (page == 1) apps(d, c, L, R, top, kT, s); else guides(d, c, L, R, top, kT, s, ms);
        c.restore(); if (maxScroll > 0) { float h = kT - top, th = Math.max(40 * s, h * h / (h + maxScroll)), ty = top + (h - th) * scroll / maxScroll; d.p.setColor(0x40FFFFFF); c.drawRoundRect(W - 14 * s, ty, W - 9 * s, ty + th, 3 * s, 3 * s, d.p); }
        if (keys) keyboard(d, c, L, R, kT, H, s);
        d.toastDraw(c, ms, (keys ? kT - 76 * s : H - 96 * s)); // "Opening ...", or why it can't
        c.restoreToCount(sc);
    }
    static void top(ThorGov.Dash d) { float[] a = d.hits[d.hn - 1]; for (int i = d.hn - 1; i > 0; i--) d.hits[i] = d.hits[i - 1]; d.hits[0] = a; } // a target inside another one answers first
    static void round(ThorGov.Dash d, android.graphics.Canvas c, int id, float l, float t, float r, float b) { d.raised(c, l, t, r, b, 18, d.pressed == id); }
    static void clipReg(ThorGov.Dash d, float l, float t, float r, float b, float top, float bot, int id) { t = Math.max(t, top); b = Math.min(b, bot); if (b - t > 12 * d.s) d.reg(l, t, r, b, id); }
    static long appsLook;
    static void apps(ThorGov.Dash d, android.graphics.Canvas c, float L, float R, float top, float bot, float s) {
        if (System.currentTimeMillis() - appsLook > 3000) { appsLook = System.currentTimeMillis(); loadApps(); } // installed or removed while the page is open
        List<App> all = apps; if (ThorGov.demoApps.contains(".")) { all = new ArrayList<>(); for (App a : apps) if (ThorGov.demoApps.contains(a.pkg)) all.add(a); }
        List<App> l = find(all, query, all == apps ? prop().getProperty("recent", "") : ""); shown = l; int n = 6; float w = (R - L) / n, h = 172 * s; int rec = 0; if (all == apps && query.trim().isEmpty()) for (String p : prop().getProperty("recent", "").split(",")) for (App a : apps) if (a.pkg.equals(p)) { rec++; break; }
        if (l.isEmpty()) { String m = apps.isEmpty() ? "Reading your apps" : "No app with this name"; d.tx(c, m, (L + R) / 2 - d.tw(m, 26, d.R6) / 2, top + 90 * s, 26, ThorGov.Dash.DIM, d.R6); maxScroll = 0; return; }
        float y = top - scroll; int i = 0;
        for (int part = rec > 0 ? 0 : 1; part < 2; part++) { int end = part == 0 ? rec : l.size(); if (rec > 0) { d.tx(c, part == 0 ? "Recent" : "All apps", L + 6 * s, y + 28 * s, 22, ThorGov.Dash.DIM, d.R7); y += 42 * s; }
            for (int col = 0; i < end; i++) { App a = l.get(i); float x = L + col * w, cx = x + w / 2; if (y + h > top && y < bot && i < 100) { int id = 1000 + i; d.pushPress(c, id, x, y, x + w, y + h); if (d.pressed == id) d.rr(c, x + 6 * s, y, x + w - 6 * s, y + h - 6 * s, 22, ThorGov.Dash.S2, 0);
                    float z = 92 * s; if (a.icon != null) { d.p.setColor(0xFFFFFFFF); src.set(0, 0, a.icon.getWidth(), a.icon.getHeight()); dst.set(cx - z / 2, y + 14 * s, cx + z / 2, y + 14 * s + z); d.p.setFilterBitmap(true); c.drawBitmap(a.icon, src, dst, d.p); } else { d.rr(c, cx - z / 2, y + 14 * s, cx + z / 2, y + 14 * s + z, 46, ThorGov.Dash.S3, 0); String f = a.label.isEmpty() ? "?" : a.label.substring(0, 1).toUpperCase(Locale.ROOT); d.tx(c, f, cx - d.tw(f, 40, d.R7) / 2, y + 74 * s, 40, ThorGov.Dash.DIM, d.R7); }
                    String t = d.fit(a.label, 21, d.R6, w - 20 * s); d.tx(c, t, cx - d.tw(t, 21, d.R6) / 2, y + 140 * s, 21, a.pkg.equals(pkg) ? ThorGov.Dash.ACC : ThorGov.Dash.WHITE, d.R6); c.restore(); clipReg(d, x, y, x + w, y + h, top, bot, id); }
                if (++col == n) { col = 0; if (i + 1 < end) y += h; } }
            y += h; }
        maxScroll = Math.max(0, y + scroll - bot + 10 * s); if (scroll > maxScroll) scroll = maxScroll;
    }
    static final android.graphics.Rect src = new android.graphics.Rect(); static final android.graphics.RectF dst = new android.graphics.RectF();
    static void guides(ThorGov.Dash d, android.graphics.Canvas c, float L, float R, float top, float bot, float s, long ms) {
        List<Hit> l = new ArrayList<>(); for (Hit h : hits) if (h.video == videos) l.add(h); list = l; float y = top - scroll, h = 104 * s; String la = last(guideGame);
        if (la != null && query.trim().isEmpty()) { String[] q = la.split("\t", 2); row(d, c, L, R, y, h, top, bot, 1312, "Continue: " + (q.length > 1 ? q[1] : q[0]), host(q[0]), videos ? 'v' : 'g', true); y += h + 10 * s; }
        for (int i = 0; i < l.size() && i < 60; i++) { Hit q = l.get(i); row(d, c, L, R, y, h, top, bot, 1100 + i, q.title, q.src, q.video ? 'v' : 'g', false); y += h + 10 * s; }
        if (l.isEmpty()) { String m = "No game is running. Type a name and press Search"; d.tx(c, m, L + 6 * s, y + 56 * s, 26, ThorGov.Dash.DIM, d.R6); y += 90 * s; }
        if (!guideFor.isEmpty()) { row(d, c, L, R, y, h, top, bot, 1313, videos ? "Search YouTube" : "Search the web", videos ? "youtube.com" : "duckduckgo.com", 's', false); y += h + 10 * s; }
        maxScroll = Math.max(0, y + scroll - bot + 10 * s); if (scroll > maxScroll) scroll = maxScroll;
    }
    static void row(ThorGov.Dash d, android.graphics.Canvas c, float L, float R, float y, float h, float top, float bot, int id, String t, String sub, char ic, boolean lit) {
        float s = d.s; if (y + h < top || y > bot) return; d.pushPress(c, id, L, y, R, y + h); d.raised(c, L, y, R, y + h, 22, d.pressed == id); icon(c, d.p, d.path, ic, L + 48 * s, y + h / 2, 34 * s, lit ? ThorGov.Dash.ORANGE : ThorGov.Dash.ACC);
        d.tx(c, d.fit(t, 26, d.R6, R - L - 120 * s), L + 92 * s, y + 46 * s, 26, ThorGov.Dash.WHITE, d.R6); d.tx(c, sub, L + 92 * s, y + 78 * s, 21, ThorGov.Dash.DIM, d.R4); c.restore(); clipReg(d, L, y, R, y + h, top, bot, id); }
    static final String[] ROWS = {"1234567890", "QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM"};
    static void keyboard(ThorGov.Dash d, android.graphics.Canvas c, float L, float R, float t, float H, float s) { // drawn by us: it needs no focus, so the game keeps the gamepad while you type
        float w = (R - L) / 10, h = 70 * s; d.p.setColor(0xFF000000); c.drawRect(0, t, d.getWidth(), H, d.p); t += 10 * s;
        for (int r = 0; r < 4; r++) { String k = ROWS[r]; float x = r == 2 ? L + w / 2 : L; for (int i = 0; i < k.length(); i++, x += w) key(d, c, x, t, x + w, t + h, String.valueOf(k.charAt(i)), 1200 + k.charAt(i), false); 
            if (r == 3) { key(d, c, x, t, x + w * 1.5f, t + h, "", 1302, false); icon(c, d.p, d.path, 'd', x + w * 0.75f, t + h / 2, 30 * s, ThorGov.Dash.WHITE); key(d, c, x + w * 1.5f, t, R, t + h, "'", 1200 + '\'', false); } t += h; }
        key(d, c, L, t, L + w * 2, t + h, "Hide", 1301, false); key(d, c, L + w * 2, t, L + w * 7.5f, t + h, "Space", 1303, false); key(d, c, L + w * 7.5f, t, R, t + h, page == 1 ? "Open" : "Search", 1305, true);
    }
    static void key(ThorGov.Dash d, android.graphics.Canvas c, float l, float t, float r, float b, String n, int id, boolean lit) { float s = d.s, g = 4 * s; if (lit) d.sheen(c, l + g, t + g, r - g, b - g, 14); else d.rr(c, l + g, t + g, r - g, b - g, 14, d.pressed == id ? ThorGov.Dash.S3 : ThorGov.Dash.S2, 0); d.tx(c, n, (l + r) / 2 - d.tw(n, 27, d.R6) / 2, (t + b) / 2 + 9 * s, 27, lit ? ThorGov.Dash.INK : ThorGov.Dash.WHITE, d.R6); d.reg(l, t, r, b, id); }

    // ---------------- tests: `echo "open com.discord" > /dev/tt_deck` and apps, guide, url X, hide, close, manager, back, pad, bar, find X, tap N, state
    static void cmd(String v) { String[] a = v.split(" ", 2); String x = a.length > 1 ? a[1] : ""; ThorGov.Dash d = ThorGov.dash; if (d != null) d.touchAt = System.currentTimeMillis();
        switch (a[0]) { case "apps": manager(1); break; case "guide": manager(2); break; case "manager": manager(0); break; case "hide": hide(false); break; case "close": hide(true); break; case "back": goBack(); break; case "game": backToGame(false); break; case "pad": keysToApp(!toApp); break; case "url": openUrl(x); break;
            case "open": ex.execute(() -> { loadApps(); for (int i = 0; i < 60 && appsBusy; i++) sleep(100); for (App p : apps) if (p.pkg.equals(x)) { openApp(p); return; } log("not installed: " + x); }); break;
            case "bar": ThorGov.ui.post(() -> { if (handle != null) { handle.set(true); ThorGov.ui.removeCallbacks(handle.shut); } }); break; case "find": query = x; if (d != null) d.kick(); break; case "scroll": scroll = ThorGov.num(x, 0); if (d != null) d.kick(); break; case "tap": if (d != null) { int id = (int) ThorGov.num(x, -1); ThorGov.ui.post(() -> d.press(id)); } break;
            case "state": log("state: app " + pkg + (panelOn ? " in the panel (display " + vd + ")" : "") + ", page " + page + ", pad " + (toApp ? "app" : "game") + ", focus on " + focusDisp() + ", handle " + (handle != null) + ", on top " + over + ", waiting " + gamePkg + " (" + gameName + "), " + apps.size() + " apps, guides " + hits.size() + " (" + guideFor + ")"); } }
    static void selfTest() {
        if (focusIn("a\n  FocusedDisplayId: 4\n b") != 4 || focusIn("x") != -1) throw new AssertionError("focus display");
        List<App> l = new ArrayList<>(); for (String n : new String[]{"Discord", "My Files", "Disney", "File Manager"}) { App a = new App(); a.label = n; a.pkg = n; l.add(a); }
        if (find(l, "fil", "").size() != 2 || !find(l, "di", "").get(0).label.equals("Discord") || find(l, "zz", "").size() != 0 || !find(l, "", "Disney").get(0).label.equals("Disney") || find(l, "", "Disney").size() != 4 || !find(l, "man fi", "").get(0).label.equals("File Manager")) throw new AssertionError("app search");
        Hit w = parseWiki("[\"hades\",[\"Hades\",\"Hades II\"],[\"\",\"\"],[\"https:\\/\\/strategywiki.org\\/wiki\\/Hades\",\"https:\\/\\/strategywiki.org\\/wiki\\/Hades_II\"]]", "Hades"); if (w == null || !w.url.equals("https://strategywiki.org/wiki/Hades") || parseWiki("[\"x\",[],[],[]]", "x") != null) throw new AssertionError("strategywiki");
        List<Hit> st = parseSteam("<a href=\"https://steamcommunity.com/sharedfiles/filedetails/?id=42&x=1\" class=\"a\"><div class=\"workshopItemTitle\">All bosses &amp; tips&#x27;s</div></a>"); if (st.size() != 1 || !st.get(0).title.equals("All bosses & tips's") || !st.get(0).url.endsWith("?id=42")) throw new AssertionError("steam guides");
        List<String> yw = Arrays.asList("org.cromite.cromite/x.Main"), ya = Arrays.asList("org.cromite.cromite/x.Main", "com.google.android.apps.youtube.music/.U", "app.morphe.android.youtube/.UrlActivity");
        if (!"app.morphe.android.youtube/.UrlActivity".equals(ytPick("org.cromite.cromite/x.Main", ya, yw)) || !"app.morphe.android.youtube/.UrlActivity".equals(ytPick("android/com.android.internal.app.ResolverActivity", ya, yw)) || !"com.google.android.youtube/.UrlActivity".equals(ytPick("com.google.android.youtube/.UrlActivity", ya, yw))
            || ytPick("org.cromite.cromite/x.Main", yw, yw) != null || ytPick(null, ya.subList(0, 2), yw) != null || comps("2 activities found:\n  Activity #0:\n    priority=0 match=0x5\n    a.b/.C\n").size() != 1
            || !isYt("https://m.youtube.com/results?search_query=x") || !isYt("https://youtu.be/x") || isYt("https://notyoutube.com/") || isYt("https://duckduckgo.com/?q=youtube.com")) throw new AssertionError("link apps");
        if (ready("Hades", "").size() < 6 || !ready("Hades", "elysium").get(0).url.contains("Hades+elysium") || !ready("", "").isEmpty()) throw new AssertionError("ready searches");
        if (!"1145360".equals(steamId("[{\"appid\":\"1145350\",\"name\":\"Hades II\"},{\"appid\":\"1145360\",\"name\":\"Hades\"}]", "HADES")) || steamId("[]", "x") != null) throw new AssertionError("steam id"); System.out.println("apps and guide ok");
    }
}
