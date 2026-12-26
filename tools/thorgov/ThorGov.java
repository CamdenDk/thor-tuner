// ThorGov: Thor Tuner's performance daemon for the AYN Thor. One root app_process (started by tt.sh _gov):
//  - frame-paced CPU/GPU caps: lowest clocks that still hold the app's frame rate (scaling_max_freq + msm_performance
//    cpu_max_freq, kgsl max_pwrlevel + thermal_pwrlevel: pservice can't lift them)
//  - learns per game: lowest caps + floors, CPU/GPU bound, load each domain holds fps at, heat ceilings
//  - refresh rate per game from Thor Manager (60/120), never changed by heat
//  - fan: quiet temperature curve on the gpio5_pwm2 fan, full speed before the temperature limit
//  - bottom screen: black touch-catching overlay while the top app doesn't use it; double tap brings it back
//  - standby: 15 s without input -> both screens black with the app icon, time, date, battery; any input wakes
// Frame timing = SurfaceFlinger --latency (actual present times) of the app's layer, read over binder (no forks).
// Build: build.sh. Self-check: app_process / ThorGov test   Live probe: app_process / ThorGov probe
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.regex.*;

public class ThorGov {
    static final String M = modDir("/data/adb/modules/thor_tuner"), D = "/data/adb/thor_tuner";
    // the module folder = where tt.sh started us from (CLASSPATH=$M/thorgov.dex): /data/adb/modules/thor_tuner with Magisk, /data/thor_tuner
    // without. Hardcoding the Magisk path left a no-Magisk install with no config.default (every default off) and no fonts
    static String modDir(String def) { String cp = System.getProperty("java.class.path", ""); int i = cp.lastIndexOf('/');
        String d = i > 0 && cp.endsWith("/thorgov.dex") && cp.indexOf(':') < 0 ? cp.substring(0, i) : null; return d != null && new File(d + "/tt.sh").exists() ? d : def; }
    static final String CPUF = "/sys/devices/system/cpu/cpufreq/policy", KGSL = "/sys/class/kgsl/kgsl-3d0/";
    static final String FAN = "/sys/class/gpio5_pwm2/", DDR = "/sys/devices/system/cpu/bus_dcvs/DDR/soc:qcom,memlat:ddr:gold/min_freq",
        DDR_BW = "/sys/devices/system/cpu/bus_dcvs/DDR/24091000.qcom,bwmon-ddr/min_freq"; // the only DDR voter whose floor holds (memlat ones are capped at 1555 or ignored)
    // DDR floor steps: 547 = let it scale; raised only when fps lags with a busy domain that can't go higher (clocks/heat at top)
    static final long[] DDR_F = {547000, 1708000, 2092000, 2736000}; static int ddrLvl, fpsAtDdr; static long ddrAt, ddrBlock; static boolean ddrUp;
    static final int FAN_MIN = 4000, FAN_MAX = 50000; // duty of a 50000 period: 4000 = 2100 rpm, 50000 = 12300 rpm

    // ---------------- small io helpers
    static String read(String p) {
        if (p.startsWith("/sys/") || p.startsWith("/proc/")) { String s = readSys(p); if (s == null) return null; int e = s.indexOf('\n'); return e < 0 ? s : s.substring(0, e); }
        try (BufferedReader r = new BufferedReader(new FileReader(p))) { return r.readLine(); } catch (Exception e) { return null; }
    }
    // The control loop reads ~40 sysfs/proc files every 250 ms: opening a FileReader each time was ~20% of its CPU.
    // Kept open and re-read from 0; on any error the fd is dropped and the next call reopens it.
    static final Map<String, RandomAccessFile> fds = new HashMap<>(); static byte[] rbuf = new byte[4096];
    // v5.6 audit: per-process files (/proc/<pid>/..., every game thread's stat, every app's cmdline) are read once and closed: cached,
    // a thread or app that ended kept its fd forever (never read again = never dropped). Only stable files stay open, at most 256
    static boolean cacheable(String p) { return !(p.length() > 6 && p.startsWith("/proc/") && Character.isDigit(p.charAt(6)) || p.startsWith("/proc/self/")); }
    static synchronized String readSys(String p) {
        boolean keep = cacheable(p);
        for (int tries = 0; tries < 2; tries++) {
            RandomAccessFile f = keep ? fds.get(p) : null;
            try {
                if (f == null) { f = new RandomAccessFile(p, "r"); if (keep) { if (fds.size() >= 256) { for (RandomAccessFile o : fds.values()) try { o.close(); } catch (Exception x) { } fds.clear(); } fds.put(p, f); } }
                f.seek(0); int n = 0;
                for (int r; (r = f.read(rbuf, n, rbuf.length - n)) > 0; ) { n += r; if (n == rbuf.length) rbuf = Arrays.copyOf(rbuf, n * 2); }
                String out = new String(rbuf, 0, n, "ISO-8859-1"); if (!keep) f.close(); return out;
            } catch (Exception e) { fds.remove(p); try { if (f != null) f.close(); } catch (Exception x) { } if (!keep) return null; }
        }
        return null;
    }
    // whitespace-separated numbers of s[a,b) from field `from` on into out (non-numbers -> -1); returns the field count
    static int fields(String s, int a, int b, int from, long[] out) {
        int f = -1; boolean in = false; long v = 0; boolean ok = true;
        for (int i = a; i <= b; i++) {
            char c = i < b ? s.charAt(i) : ' ';
            if (c > ' ') { if (!in) { in = true; f++; v = 0; ok = true; } if (c >= '0' && c <= '9') v = v * 10 + (c - '0'); else ok = false; }
            else if (in) { in = false; int k = f - from; if (k >= 0 && k < out.length) out[k] = ok ? v : -1; }
        }
        return f + 1;
    }
    static List<String> lines(String p) {
        List<String> l = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new FileReader(p))) { for (String s; (s = r.readLine()) != null; ) l.add(s); } catch (Exception e) {}
        return l;
    }
    static final Pattern WS = Pattern.compile("\\s+");
    static long num(String s, long def) { try { s = s.trim(); int i = 0; while (i < s.length() && !Character.isWhitespace(s.charAt(i))) i++; return Long.parseLong(s.substring(0, i)); } catch (Exception e) { return def; } }
    static boolean write0(String p, Object v) { return write1(p, v) == 0; }
    // 0 written, 1 couldn't open (permission, missing), 2 the file refused the value (EINVAL: sysfs errors come back on write)
    static int write1(String p, Object v) {
        FileOutputStream o; try { o = new FileOutputStream(p); } catch (Exception e) { return 1; }
        try { o.write(String.valueOf(v).getBytes()); return 0; } catch (Exception e) { return 2; } finally { try { o.close(); } catch (Exception e) { } }
    }
    // tuner apps (ClusterTune) chmod cpufreq files read-only to pin their values: give the write bit back and retry.
    // Only when the open failed: a refused value used to fork a chmod on every retry (4x a second for a value the kernel never takes)
    static boolean write(String p, Object v) { int r = write1(p, v); if (r == 0) return true; if (r == 2 || !p.startsWith("/sys/")) return false; sh("chmod 664 '" + p + "'"); return write0(p, v); }
    static java.util.function.Function<String, String> shHook; // tests: a simulated shell + Settings (no device)
    static String sh(String cmd) {
        if (shHook != null) return shHook.apply(cmd);
        try {
            Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            String out = slurp(p.getInputStream()); p.waitFor(); return out.trim();
        } catch (Exception e) { return ""; }
    }
    static String slurp(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }
    static boolean quiet, testing; // self-test: no log lines (testing: the whole self-test run)
    static void log(String s) {
        if (quiet || testing) return;
        File f = new File(D + "/gov.log");
        if (f.length() > 262144) f.renameTo(new File(D + "/gov.log.1"));
        try (FileWriter w = new FileWriter(f, true)) { w.write(String.format("%tF %<tT %s%n", new Date(), s)); } catch (Exception e) {}
    }

    // ---------------- config (module defaults + user overrides), reloaded when either file changes
    static final Map<String, String> cfg = new java.util.concurrent.ConcurrentHashMap<>(); // read from other threads (standby, Thor Manager)
    // config.default then config.prop (prop wins). Compared by content, not mtime: Android's mtime is whole seconds and `tt.sh set` deletes the
    // line then appends it, so a read between the two (key missing = default) was kept for good (standby came on with standby=0, 2026-12-19).
    // The new values replace the old without a moment where the default shows through.
    static void loadCfg() {
        Map<String, String> n = new HashMap<>();
        for (String f : new String[]{M + "/config.default", D + "/config.prop"}) for (String l : lines(f)) { int i = l.indexOf('='); if (i > 0 && !l.startsWith("#")) n.put(l.substring(0, i).trim(), l.substring(i + 1).trim()); }
        if (n.isEmpty() || n.equals(cfg)) return; // unreadable for a moment: keep what we have
        cfg.putAll(n); cfg.keySet().retainAll(n.keySet());
    }
    static boolean on(String k) { return "1".equals(cfg.get(k)); }
    static int ci(String k, int def) { return (int) num(cfg.getOrDefault(k, ""), def); }
    // the heat limit, one value everywhere (control, warnings, Thor Manager, HDR): 60..85 C whatever config.prop holds (user 2026-12-11: never above 85)
    static int tempLimit() { return Math.max(60, Math.min(85, ci("temp_limit", 85))); }

    static Properties props(String p) { Properties x = new Properties(); try (FileInputStream in = new FileInputStream(p)) { x.load(in); x.keySet().removeIf(k -> String.valueOf(k).indexOf('\u0000') >= 0); /* a power loss in an old build left a NUL key */ } catch (FileNotFoundException e) { } catch (Exception e) { log("read " + p + " failed: " + e); } return x; }
    static void save(Properties x, String p) { if (testing && p.startsWith(D + "/")) return; // the self-test is a second process: saving its copies clobbered the live daemon's state (the heat-dim brightness note -> top screen left at 40%) and learned clocks
        // one writer at a time (tick, standby, wake and UI threads all save gov.state: two writers interleaved in the same .tmp),
        // fsync before the rename (a power loss right after left an empty gov.state = every restore record gone)
        synchronized (saveLock) {
            try (FileOutputStream o = new FileOutputStream(p + ".tmp")) { x.store(o, null); o.getFD().sync(); }
            catch (Exception e) { log("save " + p + " failed: " + e); return; }
            if (!new File(p + ".tmp").renameTo(new File(p))) log("save " + p + ": rename failed");
        } }
    static final Object saveLock = new Object();

    // ---------------- binder services (hidden APIs through reflection; app_process has no hidden-API limits)
    // Android's system process restarted (a crash in it takes every app down, but not us): each binder we hold is dead for good, so Thor
    // Manager, Auto Hz and the standby would stay broken until a reboot. Leave; tt.sh _gov starts a fresh daemon once Android is up (exit 5)
    static void watchSystem(String service) {
        try {
            Class<?> dr = Class.forName("android.os.IBinder$DeathRecipient");
            Object r = java.lang.reflect.Proxy.newProxyInstance(dr.getClassLoader(), new Class<?>[]{dr}, (p, m, a) -> {
                if (m.getName().equals("binderDied")) systemDied();
                return m.getName().equals("hashCode") ? (Object) 5 : m.getName().equals("equals") ? (Object) (p == a[0]) : m.getName().equals("toString") ? "sysdeath" : null; });
            Class.forName("android.os.IBinder").getMethod("linkToDeath", dr, int.class).invoke(svc(service), sysDeath = r, 0);
        } catch (Throwable t) { log("system watch failed: " + t); }
    }
    static Object sysDeath; // kept: a collected recipient never fires
    static void systemDied() {
        stalled = true; log("Android restarted (its system process died): starting again with it");
        Thread k = new Thread(() -> { try { Thread.sleep(4000); } catch (InterruptedException e) { } Runtime.getRuntime().halt(5); }, "halt"); k.setDaemon(true); k.start(); // the exit hooks talk to dead services: never hang in them
        System.exit(5);
    }
    static Object svc(String n) throws Exception { return Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, n); }
    static Object sf, wms, power, atm; static volatile int topTaskId = -1;
    // dumpAsync + pipe: the service writes, then closes its end, so reading to EOF never deadlocks on a full pipe
    static String dump(Object binder, String... args) {
        try {
            Class<?> pfd = Class.forName("android.os.ParcelFileDescriptor");
            Object[] p = (Object[]) pfd.getMethod("createPipe").invoke(null);
            binder.getClass().getMethod("dumpAsync", FileDescriptor.class, String[].class).invoke(binder, pfd.getMethod("getFileDescriptor").invoke(p[1]), args);
            pfd.getMethod("close").invoke(p[1]);
            try (InputStream in = (InputStream) Class.forName("android.os.ParcelFileDescriptor$AutoCloseInputStream").getConstructor(pfd).newInstance(p[0])) { return slurp(in); }
        } catch (Throwable e) { return ""; }
    }
    static boolean interactive() {
        try {
            Object pm = Class.forName("android.os.IPowerManager$Stub").getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, power);
            return (Boolean) pm.getClass().getMethod("isInteractive").invoke(pm);
        } catch (Throwable e) { return true; }
    }
    // Visible top package per display: [0] = top screen (display 0), [1] = the other screen (null = nothing but home)
    static Method getTasksM; static Object[] getTasksA;
    // Which game inside an app (emulators run many under one package): the task's title if the app set one (games' names),
    // else the intent's data (ROM URI). null = the app itself. Learning keys become pkg#<id> so each game learns its own.
    static volatile String topGame;
    // GameNative (Wine): one task and one process for every game. While Wine runs, the game = the active container's exe
    // (home/xuser -> xuser-<id>/.container "executablePath"); its frames come from gamescope's own layer "gndrm-scanout#N".
    static final String GN = "app.gamenative", GN_HOME = "/data/data/app.gamenative/files/imagefs/home/xuser", GN_LAYER = "gndrm-scanout#";
    static final String DD = "com.droiddeck.launcher", DD_LAYER = "droiddeck_wayland_game#"; // DroidDeck's Steam UI and its games draw in this package-less layer
    // DroidDeck (Steam in a Linux container, v0.8): its menus (the Steam UI) and every game share one task, one process group and one layer.
    // A game runs exactly as long as Steam's reaper lives: "reaper SteamLaunch AppId=<id> -- <proton> waitforexitandrun <path>/<game>.exe"
    // (Steam's own launch line, logged in DroidDeck's console_log). No reaper = DroidDeck's menus = not a game (user 2026-12-18: its menu is
    // what launches games): no session, clocks left to Android. Each game learns its own clocks as com.droiddeck.launcher#<exe name>.
    static final String DD_STEAM = "/data/data/" + DD + "/files/linuxfs/root/.local/share/Steam/steamapps/";
    static final Pattern DD_APP = Pattern.compile("AppId=(\\d+)"), DD_EXE = Pattern.compile("(?i)([^\\x00'\"]+?\\.exe)(?=[\\x00'\"]|$)"),
        WINE_SYS = Pattern.compile("(?i)steam|services|explorer|winedevice|plugplay|svchost|rpcss|conhost|start|wineboot|tabtip|rundll32|cmd|winemenubuilder|iexplore");
    static String ddId, ddName; static int ddPid, ddUid; static long ddAt;
    static String ddGame() {
        long ms = System.currentTimeMillis(); if (ms - ddAt < 3000) return ddId; ddAt = ms;
        if (ddPid > 0) { String[] g = ddLaunch(cmdline(ddPid)); if (g != null && g[0].equals(ddId)) return ddId; } // same game still running: no /proc scan
        ddId = null; ddName = null; ddPid = 0;
        if (ddUid <= 0) ddUid = uidOfPkg(DD);
        File[] ps = new File("/proc").listFiles(); if (ps == null) return null;
        for (File p : ps) {
            char ch = p.getName().charAt(0); if (ch < '0' || ch > '9') continue;
            int pid; try { pid = Integer.parseInt(p.getName()); } catch (NumberFormatException e) { continue; }
            String[] g = ddLaunch(cmdline(pid)); if (g == null) continue;
            if (ddUid > 0 && procUid(pid) != ddUid) continue; // another app's Steam
            ddPid = pid; ddId = g[0]; ddName = ddTitle(g[1]); return ddId;
        }
        return null;
    }
    static String[] ddLaunch(String c) { // NUL-separated argv of Steam's game launch -> {game id (exe name, else app<appid>), appid}, else null
        if (c == null || !c.contains("SteamLaunch")) return null;
        Matcher a = DD_APP.matcher(c); if (!a.find()) return null;
        String exe = null; Matcher m = DD_EXE.matcher(c); while (m.find()) exe = exeName(m.group(1)).trim(); // the last .exe is the game (the proton path before it has none)
        if (exe != null && (exe.isEmpty() || WINE_SYS.matcher(exe).matches())) exe = null;
        return new String[]{exe != null ? exe : "app" + a.group(1), a.group(1)};
    }
    static String ddTitle(String app) { // Steam's name for it ("Juice Galaxy"); non-Steam games added to Steam have no manifest: the exe name stays
        try { Matcher m = Pattern.compile("\"name\"\\s+\"([^\"]+)\"").matcher(new String(java.nio.file.Files.readAllBytes(new File(DD_STEAM + "appmanifest_" + app + ".acf").toPath()), "UTF-8")); if (m.find()) return m.group(1); } catch (Throwable e) { }
        return null;
    }
    static String cmdline(int pid) { // whole argv, NULs kept (/proc sizes read 0: read until EOF)
        try (java.io.FileInputStream in = new java.io.FileInputStream("/proc/" + pid + "/cmdline")) { byte[] b = new byte[4096]; int n = 0, r; while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r; return n == 0 ? null : new String(b, 0, n, "UTF-8"); } catch (Throwable e) { return null; }
    }
    // Game launchers (DroidDeck, GameNative, GameHub): the app itself is a menu, not a game. Only while one of its games runs is it a game
    static boolean launcher(String p) { return DD.equals(p) || GN.equals(p) || GH.equals(p) || PN.equals(p); }
    static String launcherGame(String p) { return DD.equals(p) ? ddGame() : GN.equals(p) ? gnGame() : GH.equals(p) ? ghGame() : PN.equals(p) ? pnGame() : null; }
    // Peanuts Native (user 2026-12-18): its library, settings and game builds are an app, never managed. A Switch game runs in its GameActivity:
    // only then is it a game. visibleTop sets pnPlaying from the visible tasks' top activity; the game's title ID is the first entry of
    // files/peanuts-recent.json (GameActivity.onCreate puts it first). Peanuts also picks the panel rate itself for its game (appHz)
    static final String PN = "dev.nxnative.android.peanuts";
    static volatile boolean pnPlaying; static String pnId, pnName; static long pnMt = -1;
    static String pnGame() {
        if (!pnPlaying) return null;
        try {
            File f = new File("/data/data/" + PN + "/files/peanuts-recent.json"); long mt = f.lastModified();
            if (mt != pnMt) { pnMt = mt; String[] e = pnFirst(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8")); if (e != null) { pnId = e[0]; pnName = e[1]; } }
        } catch (Throwable e) { }
        return pnId != null ? pnId : "game";
    }
    static String[] pnFirst(String json) { // [{"title_id":"0100..","name":".."},..] -> {title ID, name or null} of the first entry (keys in any order)
        int a = json.indexOf('{'), b = a < 0 ? -1 : json.indexOf('}', a); if (b < 0) return null;
        String o = json.substring(a, b);
        Matcher t = Pattern.compile("\"title_id\"\\s*:\\s*\"([0-9A-Fa-f]{16})\"").matcher(o); if (!t.find()) return null;
        Matcher n = Pattern.compile("\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(o);
        return new String[]{t.group(1).toUpperCase(Locale.ROOT), n.find() ? n.group(1).replace("\\\"", "\"").replace("\\/", "/") : null};
    }
    // An emulator showing its own screens (game list, settings, profiles, pickers) is an app, not a game (user 2026-12-18). Only emulators whose
    // game runs in an activity of its own: ARMSX2 and PPSSPP draw menu and game in one activity (never matched here, as before)
    static final Pattern MENU_ACT = Pattern.compile("(\\.ui\\.main\\.\\w*MainActivity|\\.(RomListActivity|GalleryActivity|LibraryActivity|GamesActivity|ModePickerActivity|SplashActivity|BootSplashActivity|ScanRomsActivity|\\w*(Prefs|Settings|Setup|Profiles?|Picker|Import|Export|Backup|Updates?|Config|Monitor|Cheats|CheatEditor|Achievements|SaveManager|GameStorage|TexturePacks|Convert|UserData|Diagnostic|Logcat|Launcher)Activity))(\\$\\w+)?$");
    static final String[] visCls = new String[2], visPkg = new String[2];
    static boolean onMenu(String p) { if (p == null) return false; for (int i = 0; i < 2; i++) if (p.equals(visPkg[i]) && visCls[i] != null && MENU_ACT.matcher(visCls[i]).find()) return true; return false; }
    // DroidDeck's own performance settings (its Settings, shared_prefs/session.xml): "hold GPU at max clock" (gpuClockPin: it pins the GPU from
    // its own process through /dev/kgsl-3d0, and our GPU cap held that pin down: its clocks log read "gpu 401/401(of 692)") and the cores it
    // gives the game (gameCpus: the game's CPU affinity; a parked core is taken from the game). In its games the module honours both: GPU left
    // at the top (only the heat limit still lowers it), no core parking. Its CPU clocks stay ours: DroidDeck has no CPU clock setting.
    static boolean ddPin; static String ddCpus = ""; static long ddPrefMt = -1;
    static void ddPrefs() {
        File f = new File("/data/data/" + DD + "/shared_prefs/session.xml"); long mt = f.lastModified(); if (mt == ddPrefMt) return; ddPrefMt = mt;
        String x = ""; try { x = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"); } catch (Throwable e) { }
        ddPrefsFrom(x);
    }
    static void ddPrefsFrom(String x) {
        ddPin = Pattern.compile("name=\"gpuClockPin\"\\s+value=\"true\"").matcher(x).find();
        Matcher m = Pattern.compile("name=\"gameCpus\">([^<]*)<").matcher(x); ddCpus = m.find() ? m.group(1).trim() : "";
    }
    static boolean ddRun() { return DD.equals(sPkg); }
    // GameHub (Wine): PC games draw in gamescope's package-less "GameScope direct#N"; the game = last argument of its launcher.exe
    static final String GH = "com.xiaoji.egggame", GH_LAYER = "GameScope direct#", GH_LAUNCHER = "com.xiaoji.egggame/files/usr/embedded/launcher.exe";
    static String ghId; static long ghAt;
    static String ghGame() {
        long ms = System.currentTimeMillis(); if (ms - ghAt < 5000) return ghId; ghAt = ms; ghId = null;
        File[] ps = new File("/proc").listFiles(); if (ps == null) return null;
        for (File p : ps) {
            char ch = p.getName().charAt(0); if (ch < '0' || ch > '9') continue;
            try (BufferedReader r = new BufferedReader(new FileReader(new File(p, "cmdline")))) { String a = ghExe(String.valueOf(r.readLine())); if (a != null) return ghId = a; } catch (Throwable e) { } // /proc sizes read 0: no readAllBytes
        }
        return null;
    }
    static String ghExe(String cmdline) { // NUL-separated argv of GameHub's launcher.exe -> game exe name, else null
        if (!cmdline.contains(GH_LAUNCHER)) return null;
        int e = cmdline.length(); while (e > 0 && cmdline.charAt(e - 1) == '\0') e--; // it pads its rewritten argv with NULs
        String x = exeName(cmdline.substring(cmdline.lastIndexOf('\0', e - 1) + 1, e));
        return x.isEmpty() ? null : x;
    }
    static String exeName(String path) { String x = path.replace('\\', '/'); return x.substring(x.lastIndexOf('/') + 1).replaceAll("(?i)\\.exe$", ""); }
    static String gnId; static long gnAt;
    static String gnGame() {
        long ms = System.currentTimeMillis(); if (ms - gnAt < 5000) return gnId; gnAt = ms; gnId = null;
        if (!wineRunning()) return null; // GameNative's own menus learn as the app
        try {
            File h = new File(GN_HOME).getCanonicalFile();
            String id = gnExe(new String(java.nio.file.Files.readAllBytes(new File(h, ".container").toPath()), "UTF-8"));
            gnId = id.isEmpty() ? h.getName().replaceFirst("^xuser-", "") : id;
        } catch (Throwable e) { }
        return gnId;
    }
    static String gnExe(String container) {
        Matcher m = Pattern.compile("\"executablePath\":\"([^\"]*)\"").matcher(container);
        return exeName(m.find() ? m.group(1).replace("\\/", "/") : "");
    }
    static boolean wineRunning() {
        File[] ps = new File("/proc").listFiles(); if (ps == null) return false;
        for (File p : ps) {
            char ch = p.getName().charAt(0); if (ch < '0' || ch > '9') continue;
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(new File(p, "comm")))) { if ("wineserver".equals(r.readLine())) return true; } catch (Throwable e) { }
        }
        return false;
    }
    static String idTitle, topTitle; // whole name from the launch URI (gameId's key keeps its old cut start so learned/user keys still match)
    static String gameId(Object t, Class<?> c, String pkg) {
        idTitle = null;
        if (launcher(pkg)) { // the running game's process names it; none = the launcher's menus (its task label / intent data are no game)
            String id = launcherGame(pkg); if (id == null) return null;
            if (DD.equals(pkg)) idTitle = ddName != null ? ddName : id.replace('_', ' ');
            if (PN.equals(pkg) && pnName != null) idTitle = pnName;
            id = id.replaceAll("[^A-Za-z0-9._ -]", "").trim(); if (id.length() > 48) id = id.substring(0, 48);
            return id.isEmpty() ? null : id;
        }
        String id = null;
        if (id == null) try { Object td = c.getField("taskDescription").get(t); Object l = td == null ? null : td.getClass().getMethod("getLabel").invoke(td); if (l != null && !l.toString().trim().isEmpty() && !l.toString().equals(appName(pkg))) id = l.toString(); } catch (Throwable e) { }
        if (id == null) try { Object in = c.getField("baseIntent").get(t); Object d = in == null ? null : in.getClass().getMethod("getDataString").invoke(in); if (d != null) { String u = d.toString(); id = u.substring(u.lastIndexOf('/') + 1); try { id = java.net.URLDecoder.decode(id, "UTF-8"); String n = id.substring(id.lastIndexOf('/') + 1); idTitle = n.substring(n.lastIndexOf(':') + 1); id = idTitle; } catch (Throwable e) { } } } catch (Throwable e) { }
        if (id == null) try { Object in = c.getField("baseIntent").get(t); // Dolphin: the ROM path rides in an extra
            Object x = in == null ? null : in.getClass().getMethod("getStringExtra", String.class).invoke(in, "AutoStartFile");
            if (x == null && in != null) { Object a = in.getClass().getMethod("getStringArrayExtra", String.class).invoke(in, "AutoStartFiles"); if (a instanceof String[] && ((String[]) a).length > 0) x = ((String[]) a)[0]; }
            if (x != null) { String u = x.toString(); id = u.substring(u.lastIndexOf('/') + 1); }
        } catch (Throwable e) { }
        if (id == null && pkg.contains("melonds")) id = mdGame(t, c, pkg);
        if (id == null) id = romFd(pkg);
        if (id == null && emuLog(pkg)) id = elGame; // started from the emulator's own menu: no intent data, its log names the game
        if (id == null) return null;
        id = id.replaceAll("[^A-Za-z0-9._ -]", "").trim(); if (id.length() > 48) id = id.substring(0, 48);
        return id.isEmpty() ? null : id;
    }
    // melonDS reads the ROM into memory (no open fd), has no log, and Android strips the launch extras from getTasks. While
    // in game it rewrites files/rom_data.json every 10 s with the running game's totalPlayTime grown: that entry is the game.
    // Until the first growth: the newest lastPlayed if under 3 min old (its own ROM list sets it; Cocoon's LAUNCH_ROM doesn't)
    static String mdGame(Object t, Class<?> c, String pkg) {
        try {
            Object comp = c.getField("topActivity").get(t);
            if (!String.valueOf(comp.getClass().getMethod("getClassName").invoke(comp)).endsWith("EmulatorActivity")) { mdPlay = null; mdId = null; mdMt = 0; return null; } // ROM list = the app
            int tk = c.getField("taskId").getInt(t); if (tk != mdTask) { mdTask = tk; mdPlay = null; mdId = null; mdMt = 0; mdSince = System.currentTimeMillis(); } // started again without its ROM list in between: not the game from before
            File f = new File("/data/data/" + pkg + "/files/rom_data.json"); long mt = f.lastModified();
            if (mt != mdMt) { mdMt = mt; Map<String, Long> now = new HashMap<>(); // visibleTop runs every tick: parse only when the file changes
                mdId = mdPick(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"), mdPlay, now, mdId, mdSince + 165000); mdPlay = now; }
            if (mdId != null) idTitle = mdId;
            return mdId;
        } catch (Throwable e) { return null; }
    }
    static Map<String, Long> mdPlay; static String mdId; static long mdMt, mdSince; static int mdTask = -1;
    static String mdPick(String json, Map<String, Long> prev, Map<String, Long> out, String cur, long now) { // rom_data.json -> the running game's name
        java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("MMM d, yyyy h:mm:ss a", Locale.US);
        String best = null, grew = null; long bestAt = 0;
        for (String e : json.split("\\{\"name\":")) {
            String name = jStr(e, "^"), lp = jStr(e, "\"lastPlayed\":");
            if (name == null) continue;
            Matcher m = Pattern.compile("\"totalPlayTime\":(\\d+)").matcher(e); long pt = m.find() ? Long.parseLong(m.group(1)) : 0; out.put(name, pt);
            Long p = prev == null ? null : prev.get(name); if (p != null && pt > p) grew = name;
            if (lp != null) try { long at = df.parse(lp.replace('\u202f', ' ')).getTime(); if (at > bestAt) { bestAt = at; best = name; } } catch (Throwable x) { }
        }
        return grew != null ? grew : cur != null ? cur : now - bestAt < 180000 ? best : null;
    }
    static String jStr(String s, String key) { // a JSON string value after key, \\uXXXX / \\x unescaped
        Matcher m = Pattern.compile(key + "\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(s); if (!m.find()) return null;
        String v = m.group(1); StringBuilder b = new StringBuilder();
        for (int i = 0; i < v.length(); i++) { char ch = v.charAt(i); if (ch != '\\' || i + 1 >= v.length()) { b.append(ch); continue; }
            char n = v.charAt(++i); if (n == 'u' && i + 4 < v.length()) { b.append((char) Integer.parseInt(v.substring(i + 1, i + 5), 16)); i += 4; } else b.append(n); }
        return b.toString();
    }
    // yuzu-family emulators (Eden, Sudachi, Citron...) log "core.cpp: Loading <name> (<title id>)" and their frame generation
    // settings at each boot: read incrementally (only new bytes), at most every 3 s
    static String elPath, elPkg, elGame; static long elPos, elAt; static boolean elGenOn; static int elMult = 1;
    static volatile int elGen = 1; // frames on screen per game frame (Eden frame generation x2): Thor Manager shows the game rate
    static boolean emuLog(String pkg) { return emuLogAt("/data/media/0/Android/data/" + pkg + "/files/log", pkg); }
    static boolean emuLogAt(String dir, String pkg) {
        long ms = System.currentTimeMillis();
        if (pkg.equals(elPkg) && ms - elAt < 3000) return elGame != null;
        elAt = ms;
        File[] fs = new File(dir).listFiles((d, n) -> n.endsWith("_log.txt"));
        if (fs == null || fs.length == 0) { if (!pkg.equals(elPkg)) { elPkg = pkg; elGame = null; elGen = 1; } return false; }
        File f = fs[0]; long len = f.length();
        if (!pkg.equals(elPkg) || !f.getPath().equals(elPath) || len < elPos) { elPkg = pkg; elPath = f.getPath(); elPos = 0; elGame = null; elGenOn = false; elMult = 1; elGen = 1; }
        if (len > elPos) try (java.io.RandomAccessFile ra = new java.io.RandomAccessFile(f, "r")) {
            long from = Math.max(elPos, len - (4 << 20)); byte[] buf = new byte[(int) (len - from)]; ra.seek(from); ra.readFully(buf);
            String t = new String(buf, java.nio.charset.StandardCharsets.UTF_8); int end = t.lastIndexOf('\n'); if (end < 0) return elGame != null;
            for (String l : t.substring(0, end).split("\n", -1)) {
                int i = l.indexOf("Load: Loading ");
                if (i >= 0 && l.contains("core.cpp")) { int j = l.lastIndexOf(" ("); elGame = (j > i ? l.substring(i + 14, j) : l.substring(i + 14)).replace('’', '\''); }
                else if (l.contains("LogSettings:")) {
                    if (l.contains("Renderer.frame_gen: ")) elGenOn = l.trim().endsWith("true");
                    else if (l.contains("Renderer.frame_gen_multiplier: ")) elMult = (int) Math.max(1, num(l.substring(l.lastIndexOf(' ') + 1).trim(), 1));
                }
            }
            elPos = from + end + 1; elGen = elGenOn ? elMult : 1;
        } catch (Throwable e) { }
        return elGame != null;
    }
    // the header name: the game inside an emulator ("Luigi's Mansion 2 HD"), else the app's label
    static String gameTitle(String pkg) {
        String g = pkg.equals(vis[0]) ? (EMU.matcher(pkg).find() && emuLog(pkg) ? elGame : topTitle != null ? topTitle : topGame) : null; // the emulator's own log has the real title (the key from the launch URI lost its start: "rio Odyssey ...")
        if (g == null) return appName(pkg);
        g = g.replaceAll("(?i)\\.(nsp|xci|iso|chd|rvz|cso|3ds|cci|nds|z64|n64|v64|zip|7z|wbfs|gcm)$", "").replaceAll("\\[[^]]*\\]|\\([^)]*\\)", "").replace('_', ' ').trim();
        return g.isEmpty() ? appName(pkg) : g;
    }
    // the one ROM file the app has open (Dolphin keeps only the running game open; Eden keeps its whole library open, so
    // more than one = unknown). The app's pid from the small top-app cgroup; checked at most every 5 s per app
    static final java.util.regex.Pattern ROM = java.util.regex.Pattern.compile("(?i).*\\.(rvz|iso|wbfs|gcm|gcz|ciso|wad|dol|elf|chd|cso|pbp|3ds|cci|cia|nds|z64|n64|v64|nsp|xci)$");
    static String rfPkg, rfGame; static long rfAt, rfNext;
    static final Pattern EMU = Pattern.compile("(?i)dolphin|eden|yuzu|sudachi|citron|citra|azahar|lime3ds|melonds|drastic|ppsspp|aethersx2|armsx2|nethersx2|mupen|retroarch|duckstation|skyline|strato|vita3k|cemu|wiids|mgba|flycast|redream");
    static String romFd(String pkg) {
        long ms = System.currentTimeMillis();
        if (pkg.equals(rfPkg) && ms < rfNext) return rfGame;
        rfPkg = pkg; rfAt = ms; rfGame = null; rfNext = ms + (EMU.matcher(pkg).find() ? 5000 : 60000); // non-emulators: listing every open file of e.g. a launcher each 5 s was the idle loop's biggest cost
        for (int pid : procs("top-app")) {
            String cl = read("/proc/" + pid + "/cmdline"); if (cl == null || !cl.trim().equals(pkg)) continue;
            File[] fds = new File("/proc/" + pid + "/fd").listFiles(); if (fds == null) return null;
            String one = null;
            for (File f : fds) { try { String t = java.nio.file.Files.readSymbolicLink(f.toPath()).toString(); if (ROM.matcher(t).matches()) { if (one != null && !one.equals(t)) return null; one = t; } } catch (Exception e) { } }
            if (one != null) rfGame = one.substring(one.lastIndexOf('/') + 1);
            return rfGame;
        }
        return null;
    }
    static String baseKey(String pkg) { String k = sKey; if (pkg.equals(sPkg) && k != null) return k.replaceAll("#fg\\d$", ""); // running: the session's key (paused, an emulator's task label can name the game differently)
        String g = pkg.equals(vis[0]) ? topGame : null; return g == null ? pkg : pkg + "#" + g.replace(' ', '_'); } // not on screen: the game it will load is unknown, app-wide
    static String fgPkgKey(String key) { int h = key.indexOf('#'), i = key.lastIndexOf("#fg"); return h < 0 || i < 0 ? key : key.substring(0, h) + key.substring(i); } // pkg#Game#fg2 -> pkg#fg2
    static String baseKeyLive(String pkg) { String g = topGame; return g == null ? pkg : pkg + "#" + g.replace(' ', '_'); }
    static String keyOf(String pkg) { String f = fgRun(pkg); return baseKeyLive(pkg) + ("off".equals(f) ? "" : "#fg" + f); } // frame generation: its own learned clocks (generated frames need GPU headroom)
    // frame generation the running game actually started with (the Zygisk loader reads the setting only at launch): pkg -> "pid:2|3|4|off".
    // The key must not follow the setting mid-game: a new key ended the session ("game changed") and dropped the pause.
    static final Map<String, String> fgAt = new HashMap<>(); // pkg -> "pid:mode:1" (final) / "pid:mode:0" (layer not seen yet: the setting it launched with)
    static final Map<String, Long> fgSeen = new HashMap<>(); static long fgFinalAt;
    static String fgRun(String pkg) { String v = fgAt.get(pkg); return v != null ? v.split(":")[1] : user.getProperty(pkg + ".fg", "off"); }
    static void fgNote(String pkg) { // the loader writes <cache>/lsfg.log at each launch: its "Multiplier: N" is what runs (crash guard / no Zygisk = no layer = off)
        String pid = sh("pidof " + pkg).trim().split("\\s+")[0], was = fgAt.get(pkg); if (pid.isEmpty() || was != null && was.startsWith(pid + ":") && was.endsWith(":1")) return;
        long now = System.currentTimeMillis(); if (fgSeen.size() > 64) fgSeen.clear(); Long seen = fgSeen.get(pid); if (seen == null) fgSeen.put(pid, seen = now); // one entry per game pid: bounded over days of uptime
        String mode;
        if (fgWhy(pkg) != null) mode = "off:1"; // greyed out in Thor Manager: never runs, so the session key must not say #fgN
        else if (!sh("grep -m1 -o liblsfg-vk /proc/" + pid + "/maps").trim().isEmpty()) { String m = sh("grep -m1 -o 'Multiplier: [0-9]' /data/data/" + pkg + "/cache/lsfg.log").trim(); mode = m.isEmpty() ? user.getProperty(pkg + ".fg", "off") + ":1" : m.substring(m.length() - 1) + ":1"; }
        else mode = now - seen > 15000 ? "off:1" : user.getProperty(pkg + ".fg", "off") + ":0";
        if (mode.startsWith("1:")) mode = "off:1"; fgAt.put(pkg, pid + ":" + mode);
    }
    // the game's own fps (before frame generation) and the screen rate a frame-gen target needs: the one place Frame rate, Hz and FG agree on
    static int baseFrom(int out, int m, int hz, int learned) { if (m <= 1 && out > 0) return out; if (learned > 0) return learned; // the game's normal fps (learned without FG) is the truth:
        return out > 0 ? Math.round(out / (float) m) : 0; } // with FG on, output / n under-reads whenever the screen or the GPU holds it back
    static int learnedBase(String pkg) { return (int) num(learn.getProperty(baseKey(pkg) + ".basefps", learn.getProperty(pkg + ".basefps", "0")), 0); }
    static int fgBase(String pkg) { return baseFrom(pkg.equals(sPkg) ? peakFps() : 0, (int) num(fgRun(pkg), 1), curHz, learnedBase(pkg)); }
    static int fgHzFor(int base, int m) { return 120; } // frame generation always runs at 120 Hz (user 2026-12-12)
    static String fgKey(String pkg) { return baseKey(pkg) + "#fg" + user.getProperty(pkg + ".fg", "off"); }
    static boolean fgAuto(String key) { return learn.containsKey(key + ".fghz") || learn.containsKey(fgPkgKey(key) + ".fghz") || hzPref(key) == null; }
    static void fgSetHz(String pkg, String v) { // frame generation's Frame rate: auto (from the game's fps x multiplier) | 60 | 120, live if this mode is running
        String key = fgKey(pkg); int m = (int) num(user.getProperty(pkg + ".fg", "off"), 1), h = "auto".equals(v) ? fgHzFor(fgBase(pkg), m) : (int) num(v, 120);
        String suf = key.substring(key.lastIndexOf("#fg")); List<String> keys = new ArrayList<>(); keys.add(key); keys.add(fgPkgKey(key)); // every saved game of this app with this multiplier: no old value can override
        for (String k : user.stringPropertyNames()) if (k.startsWith(pkg + "#") && k.endsWith(suf + ".hz")) keys.add(k.substring(0, k.length() - 3));
        for (String k : keys) { user.setProperty(k + ".hz", String.valueOf(h)); if ("auto".equals(v)) learn.setProperty(k + ".fghz", "1"); else learn.remove(k + ".fghz"); }
        user.remove(pkg + ".fps"); save(user, D + "/gov_user.prop"); save(learn, D + "/gov_learn.prop");
        if (pkg.equals(sPkg) && key.equals(sKey) && curHz != h) reqHz = h;
    }
    // null = frame generation can run in this game, else the reason it can't (Thor Manager greys the rows out)
    static String fgWhy(String pkg) {
        if (!zygiskOn()) return zygPending() ? "Restart the Thor to finish turning on Zygisk" : "Needs Zygisk";
        String api = learn.getProperty(pkg + ".api"); // OpenGL ES games run on ANGLE (GLES over Vulkan, in the firmware) with frame generation: tools/thorfg
        if ("OpenGL ES".equals(api) && new File("/data/data/" + pkg + "/cache/angle_failed").exists()) return "This game crashed on ANGLE (OpenGL on Vulkan): frame generation can't run";
        if (api != null && !"Vulkan".equals(api) && !("OpenGL ES".equals(api) && angleOk(pkg))) return "This game draws with " + api + ": Vulkan games only";
        return null;
    }
    static boolean angleOk(String pkg) { return new File("/vendor/lib64/egl/libGLESv2_angle.so").exists() && !"0".equals(user.getProperty(pkg + ".fgangle")); }
    static boolean viaAngle(String pkg) { return !sh("grep -m1 -o 'via ANGLE' /data/data/" + pkg + "/cache/lsfg.log").trim().isEmpty(); }
    static boolean zfgFailed(String pkg) { return new File("/data/data/" + pkg + "/cache/zerofg_failed").exists(); }
    static String fgEngine(String pkg) { String e = user.getProperty(pkg + ".fge", "auto"); return "auto".equals(e) ? (fgDll() != null ? "lsfg" : "zerofg") : e; } // what the loader will use
    static boolean zygPending() { return sh("magisk --sqlite \"SELECT value FROM settings WHERE key='zygisk'\"").contains("value=1"); }
    static String hzPref(String key) { if (key.contains("#fg")) return "120"; String v = user.getProperty(key + ".hz");
        if (v == null && key.startsWith(DD + "#")) v = user.getProperty(DD + ".hz"); // DroidDeck's app-wide rate was set when all its games shared one key: each game keeps it until set on its own
        return v; } // frame generation: always 120 Hz
    static String[] visibleTop() {
        String[] r = new String[2]; String[] cl = new String[2]; boolean pn = false;
        try {
            if (atm == null) atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            if (getTasksM == null) {
                for (Method m : atm.getClass().getMethods()) if (m.getName().equals("getTasks")) getTasksM = m;
                Class<?>[] pt = getTasksM.getParameterTypes(); getTasksA = new Object[pt.length];
                for (int i = 0; i < pt.length; i++) getTasksA[i] = pt[i] == int.class ? (Object) (i == 0 ? 20 : -1) : (Object) false; // (maxNum, .., .., displayId=-1 all)
            }
            int stray = -1; String pp = null, pc = null;
            for (Object t : (List<?>) getTasksM.invoke(atm, getTasksA)) {
                Class<?> c = t.getClass();
                if (!c.getField("isVisible").getBoolean(t)) continue;
                int disp = c.getField("displayId").getInt(t);
                Object comp = c.getField("topActivity").get(t);
                if (comp == null) continue;
                String pkg = (String) comp.getClass().getMethod("getPackageName").invoke(comp);
                String cls = String.valueOf(comp.getClass().getMethod("getClassName").invoke(comp));
                if (PN.equals(pkg) && cls.endsWith(".GameActivity")) pn = pnPlaying = true; // before gameId below reads it
                if (disp > 0 && disp == Deck.vd) { if (Deck.panelOn && pp == null) { pp = pkg; pc = cls; } continue; } // the app in Deck's panel: what the bottom screen shows
                int slot = disp == 0 ? 0 : 1;
                if (slot == 0 && ownBlank(pkg, cls)) { stray = c.getField("taskId").getInt(t); continue; } // Thor Manager's own black screen on the top display (screens swapped, a launch that went astray): never the app you are using
                if (r[slot] == null) { r[slot] = pkg; cl[slot] = cls; if (slot == 0) { topTaskId = c.getField("taskId").getInt(t); topGame = isHome(pkg) ? null : gameId(t, c, pkg); topTitle = topGame == null ? null : idTitle; } } // most recent first; home/launcher has no game
            }
            if (pp != null) { r[1] = pp; cl[1] = pc; }
            strayBlank = stray; pnPlaying = pn; visPkg[0] = r[0]; visPkg[1] = r[1]; visCls[0] = cl[0]; visCls[1] = cl[1];
        } catch (Throwable e) { }
        return r;
    }

    // Thor Manager is never the game (v6.2). Its window belongs to this daemon and is no task, but its black activity and the Thor Tuner app are ones.
    static volatile int strayBlank = -1; static long topMissAt, strayAt;
    static boolean ownBlank(String pkg, String cls) { return BLANK_PKG.equals(pkg) && cls != null && cls.endsWith(".BlankActivity"); }
    static boolean ownAppBelow() { return BLANK_PKG.equals(visPkg[1]) && !ownBlank(visPkg[1], visCls[1]); } // the Thor Tuner app opened on the bottom screen: in use, not an empty screen
    /** No app visible on the top screen for a moment (Android is moving tasks, or our own black screen is over the game) doesn't mean the game was left:
     *  the last app counts for up to 3 s more. It ended the session, and with it the game's clocks and settings. */
    static String[] steady(String[] now, String[] was, long ms, boolean gameGone) {
        if (now[0] != null || was[0] == null || gameGone) { topMissAt = 0; return now; }
        if (topMissAt == 0) { topMissAt = ms; log("nothing visible on the top screen: " + was[0] + " still counts"); }
        if (ms - topMissAt < 3000) now[0] = was[0]; return now;
    }
    static void dropStray(long ms) { // our black screen belongs on the bottom display only
        int id = strayBlank; if (id < 0 || ms - strayAt < 2000) return; strayAt = ms; log("Thor Manager's black screen was on the top screen: removed");
        new Thread(() -> { try { atm.getClass().getMethod("removeTask", int.class).invoke(atm, id); } catch (Throwable t) { log("black screen: " + t); } }, "stray").start();
    }
    /** The apps that may get the session: the game on the top screen comes first, one on the bottom screen only counts when the top one shows no game. */
    static Set<String> candidates(String top, String bot) {
        Set<String> c = new HashSet<>(); if (!isHome(top) && !hands.contains(top) && gameLike(top)) c.add(top); else if (!isHome(bot) && !hands.contains(bot) && gameLike(bot)) c.add(bot); return c; }

    // ---------------- frame timing
    static final Pattern LAYER = Pattern.compile("^(?:SurfaceView\\[)?([a-zA-Z][\\w.]*)/[^#]*?(?:\\]\\(BLAST\\))?#\\d+$");
    static List<String> layersOf(Set<String> pkgs) {
        List<String> out = new ArrayList<>();
        for (String l : dump(sf, "--list").split("\n")) {
            l = l.trim();
            String sp = special(l); if (sp != null) { if (pkgs.contains(sp)) out.add(l); continue; } // package-less game layers (some have spaces)
            if (l.startsWith("Background for") || l.startsWith("Bounds for") || l.contains(" ")) continue; // containers have spaces/prefixes
            Matcher m = LAYER.matcher(l);
            if (m.matches() && pkgs.contains(m.group(1))) out.add(l);
        }
        return out;
    }
    static String special(String l) { return l.startsWith(GN_LAYER) ? GN : l.startsWith(DD_LAYER) ? DD : l.startsWith(GH_LAYER) ? GH : null; }
    static String pkgOf(String layer) { String sp = special(layer); if (sp != null) return sp; Matcher m = LAYER.matcher(layer); return m.matches() ? m.group(1) : null; }
    static long vsync = 8333333;
    // actual present times (ns, CLOCK_MONOTONIC like System.nanoTime) of the layer's last ~127 frames; null = layer gone
    static long[] presents(String layer) { return parseLatency(dump(sf, "--latency", layer)); }
    static long[] parseLatency(String d) { // header = vsync period, then "desired actual ready" per frame: the actual times
        int nl = d.indexOf('\n'); if (nl < 0) return null;
        long per = num(d.substring(0, nl), 0); if (per > 0) vsync = per;
        long[] t = new long[128], f = new long[3]; int n = 0; boolean any = false;
        for (int i = nl + 1, e; i < d.length(); i = e + 1) {
            e = d.indexOf('\n', i); if (e < 0) e = d.length();
            int c = fields(d, i, e, 0, f); if (c > 0) any = true;
            if (c < 3) continue;
            long v = f[1];
            if (v > 0 && v < Long.MAX_VALUE / 2) { if (n == t.length) { t = Arrays.copyOf(t, n * 2); latTmp = Arrays.copyOf(latTmp, n * 2); } latTmp[n] = f[0] > 0 && f[0] < v ? v - f[0] : 0; t[n++] = v; } // queued (desired) -> on screen
        }
        latN = n; return any ? Arrays.copyOf(t, n) : null;
    }
    static long[] latTmp = new long[128]; static int latN; static volatile long[] lats; static volatile int padShown = -1;
    // frames presented in the last second, and hitches: gaps longer than 1.5 frame intervals at the target rate
    static final long STILL_GAP = 100_000_000L; // Roblox menu idles with 100-250 ms gaps too
    static int[] window(long[] t, long now, int target) {
        if (t == null) return new int[]{0, 0, 0}; // layer gone (game closing): same 3 fields as below (a 2-field return threw in sample() every tick until the session ended)
        int fps = 0, jank = 0; long lim = (long) (1.5e9 / Math.max(1, target)), prev = 0;
        // exactly 1 s ending at the newest present (half a vsync off the old edge): (now-1 s, now+50 ms] was 1.05 s = 63 fps at 60 Hz,
        // which hid real drops of up to 3 fps under the deficit line. No frame for 100 ms = a stall: measured up to now as before
        long end = 0; for (long x : t) if (x <= now + 50_000_000L && x > end) end = x;
        if (end < now - 100_000_000L) end = now;
        long from = end - 1_000_000_000L + vsync / 2, idle = 0, last = 0;
        for (long x : t) {
            if (x > from && x <= end) { fps++; if (prev > 0 && x - prev > lim) jank++; if (x - (prev > 0 ? prev : from) > STILL_GAP) idle += x - Math.max(prev, from); }
            if (x <= end) last = Math.max(last, x); prev = x;
        }
        if (end - Math.max(last, from) > STILL_GAP) idle += end - Math.max(last, from); // nothing new since: still too
        // static picture (Roblox menu: 1 frame/s when nothing moves): the app isn't late, it has nothing to draw. Half the second
        // without a frame (gaps over 100 ms) = still: no fps judgement, no hitches. A shorter stall still reads as a drop
        boolean still = idle >= 500_000_000L;
        return new int[]{fps, still ? 0 : jank, still ? 1 : 0};
    }
    // round a measured rate onto the cadences a vsync-paced app can run at (hz, hz/2, hz/3, hz/4)
    static int snap(double fps, int hz) {
        for (int d = 1; d <= 4; d++) { double c = (double) hz / d; if (Math.abs(fps - c) <= Math.max(3, c * 0.07)) return (int) Math.round(c); }
        return -1; // between tiers: the app is trying for the tier above, not capped
    }
    // smallest tier (hz/4..hz/1) the frame rate fits under: what the app is aiming at
    static int tierAbove(double fps, int hz) {
        for (int d = 4; d >= 1; d--) { double c = (double) hz / d; if (fps <= c + Math.max(3, c * 0.07)) return (int) Math.round(c); }
        return hz;
    }

    // ---------------- clock domains
    static class Dom {
        String name; boolean gpu; long[] f; int top, cap, prev = -1, tceil, pceil = 999; double util; int[] cpus; // pceil: power limit ceiling (999 = none)
        double floorUtil, okU = 0.85; // okU: learned per game, the load it runs at with fps held; floorUtil: its load when the floor was found
        long[] tisLast; long lastWrite; int floorLvl = Integer.MIN_VALUE, failLvl = Integer.MIN_VALUE; long floorRetry; // lowest level that held (cap steps, parked cores below 0); retried below after 10 min. failLvl: level that lagged once (a floor needs 2)
        int lvl() { return cap - park; }
        int undoCap, undoPark; long probeAt, bigFailAt; // where a raise / extra step down started (undone together)
        int vFail; long vNext; String kErr; // applyCaps read-back: writes in a row the kernel didn't take, next retry, what it reads instead (null = applied)
        boolean refused() { return kErr != null && vFail >= 2 && !kErr.startsWith("min"); } // one miss is a race (pservice re-applies its floor every ~10 s, the perf HAL's launch boost): the retry fixes it
        int heavyLvl = Integer.MIN_VALUE, lightLvl = Integer.MIN_VALUE; // scene profiles: lowest levels that held fps in demanding areas / elsewhere
        // core parking (Qualcomm core_ctl pauses cores; the scheduler stops using them): park = cores paused, a step below the lowest clock
        String cc; int park, maxPark, ccMin0, parkWritten = -1;
        int parkEff() { return on("core_park") && !noPark() ? park : 0; }
        int ceil() { return Math.min(Math.min(tceil, pceil), "cool".equals(domMode(this)) ? coolIdx() : 999); } // heat ceiling, power limit and Thor Manager's Cool together
        int coolI = -1;
        double obsF, obsPrev; long obsAt; // highest clock it really ran at (avg per sample) this 10 s window and the last: what the game needs
        void obs(double fr, long ms) { if (ms - obsAt >= 10000) { obsPrev = obsAt == 0 ? fr * 99 : obsF; obsF = 0; obsAt = ms; } obsF = Math.max(obsF, fr); }
        double ran() { return Math.max(obsF, obsPrev); }
        // the most work (load x clock) seen in the last 5-10 s: one 250 ms sample is no measure of a spiky load. 42 of 137 "light load"
        // jumps lagged within 10 s (log 18-22 Dec 2026): sized by a quiet sample, the next heavy frame didn't fit
        double wkF, wkPrev; long wkAt;
        void work(double hz, long ms) { if (ms < wkAt || ms - wkAt >= 5000) { wkPrev = ms < wkAt || ms - wkAt >= 10000 ? 0 : wkF; wkF = 0; wkAt = ms; } wkF = Math.max(wkF, hz); }
        double peakWork() { return Math.max(wkF, wkPrev); }
        int ranIdx() { return obsPrev <= 0 || obsPrev > f[top] * 2 ? top : Math.min(top, idxAtLeast((long) ran()) + 1); } // 1 step over what it really ran at (top until one full window)
        int coolIdx() { if (coolI < 0) { coolI = 0; for (int k = 0; k <= top; k++) if (f[k] <= f[top] * 0.65) coolI = k; } return coolI; } // Cool = at most ~65% of the top clock
        boolean pinned() { return "max".equals(domMode(this)); }
        int effCap() { return boosting() && !standby ? Math.max(0, Math.min(cap, tceil) - lbCutOf(this)) : Math.min(cap, ceil()); } // loading: full clocks under the heat ceiling only (Cool / power limit apply once loaded)
        long mhz() { return f[effCap()] / (gpu ? 1000000 : 1000); }
        int idxAtLeast(long hz) { for (int i = 0; i <= top; i++) if (f[i] >= hz) return i; return top; }
        // emulation thread on this cluster: the clock it really used (its share of a core x that core's clock), highest per 30 s window.
        // It migrates between the cluster's cores (cpu3 -> 4 -> 6 in a second), so no core's load shows it: melonDS read 31-48% while the
        // thread was 93-100%, and every 2-3 step "light load" drop lagged within 5 s (6 lag cycles in 20 min, 2026-12-12 log)
        volatile double thrF, thrPrev; volatile long thrWin, thrAt; double avgF;
        void thr(double hz, long ms) { if (ms - thrWin >= 30000) { thrPrev = thrWin == 0 ? 0 : thrF; thrF = 0; thrWin = ms; } thrF = Math.max(thrF, hz); thrAt = ms; }
        int thrIdx(long ms) { return gpu || thrAt == 0 || ms - thrAt > 30000 ? -1 : idxAtLeast((long) (Math.max(thrF, thrPrev) / 0.85)); } // lowest cap keeping it under 85% of a core
    }
    static final List<Dom> doms = new ArrayList<>();
    static Dom gpuDom;
    // Built for the AYN Thor (SM8550): CPU policies 0/3/7 (little/mid/prime) + an Adreno kgsl GPU; the rest of the code indexes doms
    // in that order. Anything else (other device, firmware without these nodes) = a clear message and no restart loop (exit 4).
    static class Unsupported extends RuntimeException { Unsupported(String m) { super(m); } }
    static String where(Throwable e) { StringBuilder b = new StringBuilder(); StackTraceElement[] st = e.getStackTrace(); for (int i = 0; i < Math.min(4, st.length); i++) b.append(i == 0 ? " at " : " < ").append(st[i].getMethodName()).append(':').append(st[i].getLineNumber()); return b.toString(); } // a bare exception name in gov.log can't be traced
    static void initDoms() {
        try { initDoms0(); } catch (Unsupported u) { throw u; } catch (Exception e) { throw new Unsupported("clock tables unreadable: " + e); }
        for (Dom d : doms) if (d.f.length < 2) throw new Unsupported(d.name + " has " + d.f.length + " clock steps");
    }
    static void initDoms0() {
        doms.clear();
        for (int p : new int[]{0, 3, 7}) {
            if (!new File(CPUF + p + "/scaling_available_frequencies").exists()) throw new Unsupported("no cpufreq policy" + p + " (not an AYN Thor / SM8550 layout)");
            Dom d = new Dom(); d.name = "cpu" + p;
            TreeSet<Long> fs = new TreeSet<>();
            for (String s : read(CPUF + p + "/scaling_available_frequencies").trim().split("\\s+")) fs.add(Long.parseLong(s));
            fs.add(num(read(CPUF + p + "/cpuinfo_max_freq"), fs.last())); // prime's top (boost) step isn't in the list
            d.f = new long[fs.size()]; int i = 0; for (long x : fs) d.f[i++] = x;
            String[] rc = read(CPUF + p + "/related_cpus").trim().split("\\s+");
            d.cpus = new int[rc.length]; for (i = 0; i < rc.length; i++) d.cpus[i] = Integer.parseInt(rc[i]);
            d.top = d.cap = d.tceil = d.f.length - 1; doms.add(d);
            String cc = "/sys/devices/system/cpu/cpu" + p + "/core_ctl/";
            // little stays whole (cpu0 + this daemon on cpus 1-2); mid keeps 2 of 4, prime may go fully off
            if ("1".equals(read(cc + "enable")) && p != 0) { d.cc = cc; d.maxPark = p == 3 ? 2 : 1; d.ccMin0 = (int) num(read(cc + "min_cpus"), 0); }
        }
        Dom g = new Dom(); g.name = "gpu"; g.gpu = true;
        if (read(KGSL + "gpu_available_frequencies") == null) throw new Unsupported("no Adreno GPU clock table at " + KGSL);
        String[] gs = read(KGSL + "gpu_available_frequencies").trim().split("\\s+"); // descending = pwrlevel order
        g.f = new long[gs.length];
        for (int i = 0; i < gs.length; i++) g.f[gs.length - 1 - i] = Long.parseLong(gs[i]);
        g.top = g.cap = g.tceil = g.f.length - 1; doms.add(g); gpuDom = g;
    }
    // write caps + lowest floors. pservice re-applies its mode's limits every 10 s (max to full, mins up to 1.8 GHz, GPU
    // max_pwrlevel 0), so the caps also go where it never writes: msm_performance cpu_max_freq (the kernel takes the lowest
    // max request) and kgsl thermal_pwrlevel (beats max_pwrlevel). Its raised mins are read back every tick and undone.
    static int gpuThWritten = -1;
    // A CPU policy's scaling_max/min read back the limits in force (all QoS requests merged), not what was written:
    // max below our cap = another limit holds it lower (kernel thermal, fine); above = our cap isn't in force.
    // min is clamped to max, so under a lower thermal max it reads that max, not our floor.
    static boolean capOk(long kMax, long wMax) { return kMax > 0 && kMax <= wMax; } // the cap itself: a raised minimum under it (the kernel's touch boost) is put back too, but nothing was refused
    static boolean cpuOk(long kMax, long kMin, long wMax, long wMin) { return kMax > 0 && kMax <= wMax && kMin == Math.min(wMin, kMax); }
    // null = the kernel enforces cap step c with floor step mi (and the parked cores); else what it reads instead
    static String kErr(Dom d, int c, int mi) {
        if (d.gpu) {
            long mx = num(read(KGSL + "max_pwrlevel"), -1), mn = num(read(KGSL + "min_pwrlevel"), -1); int lv = d.f.length - 1 - c, mlv = d.f.length - 1 - mi;
            return mx == lv && mn == mlv ? null : (mx == lv ? "min raised: " : "") + "max_pwrlevel " + mx + " min_pwrlevel " + mn + " (want " + lv + "/" + mlv + ")";
        }
        String p = CPUF + d.cpus[0]; long kx = num(read(p + "/scaling_max_freq"), -1), kn = num(read(p + "/scaling_min_freq"), -1);
        if (!cpuOk(kx, kn, d.f[c], d.f[mi])) return (capOk(kx, d.f[c]) ? "min raised: " : "") + "max " + kx / 1000 + " min " + kn / 1000 + " MHz (want " + d.f[c] / 1000 + "/" + d.f[mi] / 1000 + ")";
        if (d.cc != null && d.parkWritten > 0) { long m = num(read(d.cc + "max_cpus"), -1); if (m != d.cpus.length - d.parkWritten) return "max_cpus " + m + " (want " + (d.cpus.length - d.parkWritten) + ")"; }
        return null;
    }
    // what the kernel enforces now, for a domain: the cap the governor asked for is only shown as applied when this matches
    static long kcapMhz(Dom d) {
        if (!d.gpu) return num(read(CPUF + d.cpus[0] + "/scaling_max_freq"), 0) / 1000;
        int lv = (int) Math.max(num(read(KGSL + "max_pwrlevel"), 0), num(read(KGSL + "thermal_pwrlevel"), 0));
        return d.f[Math.max(0, Math.min(d.top, d.f.length - 1 - lv))] / 1000000;
    }
    static final Object capLock = new Object(); static volatile boolean exiting; // shutdown hook releases the clocks: no tick may write caps after it
    static void applyCaps(boolean force) { synchronized (capLock) { if (exiting && !force) return; applyCaps0(force); } }
    static void applyCaps0(boolean force) {
        long now = System.currentTimeMillis();
        // the perf HAL's boost floors (mid held at 1536 MHz) keep clocks up under our caps: drop them first, or the read-back
        // below sees their floor (taking the clocks read min 902/1651 until the next pass)
        String hf = clocksOwned ? read(MSM_MIN) : null;
        if (hf != null && hf.matches("(?s).*:[1-9].*")) write(MSM_MIN, "0:0 1:0 2:0 3:0 4:0 5:0 6:0 7:0");
        for (Dom d : doms) {
            int c = d.effCap(); // exactly the logged cap (a hidden 'big core >= mid clock' lift wrote 1132-1708 while 595 was logged); a slow big core under a busy mid is woken by control0 on lag instead
            int lv = d.f.length - 1 - c;
            // minimum clock: Performance: Max pins it at the cap (as Odin's Max mode does: nothing ramps); with gov_floor a domain
            // doing work in a game keeps a floor 2 steps under its cap, so a frame doesn't start from idle (measured: the ramp, not
            // the cap, was Warframe's remaining hitches: max caps with idle minimums 5-7/min vs pinned 2-3/min)
            int mi = boosting() && !standby ? (lbPin() ? c : 0) : sPkg == null ? 0 : perfMax || d.pinned() ? c : on("gov_floor") && d.util >= 0.3 ? Math.max(0, c - 2) : 0, mlv = d.f.length - 1 - mi;
            String p = d.gpu ? null : CPUF + d.cpus[0];
            boolean off = kErr(d, c, mi) != null;
            if (!off && d.kErr != null) { if (d.refused()) log(d.name + " " + d.mhz() + " MHz in force again after " + d.vFail + " refused writes"); d.kErr = null; d.vFail = 0; d.vNext = 0; } // fixed itself (or by another writer) between our writes
            // lowered by someone else (pservice, thermal QoS): put back at most every 3 s; untouched and unparked: no blind rewrite
            boolean low = !d.gpu && num(read(p + "/scaling_max_freq"), -1) < d.f[c];
            if (!force && !off && d.prev == -2 && (now - d.lastWrite < 3000 || !low && d.parkEff() == 0)) continue;
            if (!force && off && d.prev == -2 && now < d.vNext) continue; // same cap the kernel refused last time: retry backed off, not every tick
            if (d.gpu) {
                write(KGSL + "min_pwrlevel", d.f.length - 1);
                write(KGSL + "max_pwrlevel", lv);
                if (mlv != d.f.length - 1) write(KGSL + "min_pwrlevel", mlv);
                int th = (int) num(read(KGSL + "thermal_pwrlevel"), lv);
                if (!(gpuThWritten >= 0 && th != gpuThWritten && th > lv)) { if (th != lv) write(KGSL + "thermal_pwrlevel", lv); gpuThWritten = lv; } // a lower kernel thermal level stays
            } else {
                write(p + "/scaling_min_freq", d.f[0]);
                write(p + "/scaling_max_freq", d.f[c]);
                if (mi > 0) write(p + "/scaling_min_freq", d.f[mi]);
                StringBuilder q = new StringBuilder(); for (int cpu : d.cpus) q.append(cpu).append(':').append(d.f[c]).append(' ');
                write(MSM_MAX, q.toString().trim());
                int pk = d.parkEff();
                if (d.cc != null && (pk > 0 || pk != d.parkWritten)) { // rewritten while parked: the perf HAL raises min_cpus for boosts
                    int mx = d.cpus.length - pk, mn = Math.min(d.ccMin0, mx);
                    write(d.cc + "min_cpus", mn); write(d.cc + "max_cpus", mx); write(d.cc + "min_cpus", mn); // min <= max at every step
                    d.parkWritten = pk;
                }
            }
            d.lastWrite = now; d.prev = -2;
            // verify: a cap is only "applied" once the kernel reads it back (the log and Thor Manager say so otherwise)
            String e = kErr(d, c, mi);
            if (e == null) { if (d.refused()) log(d.name + " " + d.mhz() + " MHz in force again after " + d.vFail + " refused writes"); d.vFail = 0; d.vNext = 0; }
            else { if (d.kErr != null && d.kErr.startsWith("min") != e.startsWith("min")) d.vFail = 0; d.vFail++; d.vNext = now + Math.min(10000, 250L << Math.min(d.vFail, 6));
                if (!e.startsWith("min") && (d.vFail == 2 || d.vFail % 30 == 0)) log(d.name + " cap " + d.mhz() + " MHz not in force: kernel reads " + e + " (" + d.vFail + "x, retrying)"); }
            d.kErr = e;
        }
        if (clocksOwned && num(read(DDR), 0) != 547000) write(DDR, 547000); // pservice re-pins it after boot
        int dl = perfMax && sPkg != null || boosting() && !standby && lbPin() ? DDR_F.length - 1 : ddrLvl; // Performance: Max (and loading) also holds the memory clock at its top
        if (clocksOwned && num(read(DDR_BW), 0) != DDR_F[dl]) write(DDR_BW, DDR_F[dl]); // memory clock floor (lag fallback)
    }
    static final String MSM_MIN = "/sys/kernel/msm_performance/parameters/cpu_min_freq";
    static final String MSM_MAX = "/sys/kernel/msm_performance/parameters/cpu_max_freq";
    static void markDirty() { for (Dom d : doms) d.prev = -1; }

    // utilisation of each domain relative to its current cap: busiest core x (average freq / cap freq)
    static long[][] statLast;
    // /proc/stat cpuN lines -> [total of user..steal, idle + iowait + nice] per cpu (nice: niced background work such as
    // dex2oat on the little cores must not hold a game's caps up)
    static long[][] parseStat(String s) {
        long[][] cur = new long[8][]; if (s == null) return cur; long[] f = new long[8];
        for (int i = 0, e; i < s.length(); i = e + 1) {
            e = s.indexOf('\n', i); if (e < 0) e = s.length();
            if (e - i < 5 || !s.startsWith("cpu", i) || s.charAt(i + 3) < '0' || s.charAt(i + 3) > '9') continue;
            int cpu = 0, j = i + 3; while (j < e && s.charAt(j) >= '0' && s.charAt(j) <= '9') cpu = cpu * 10 + (s.charAt(j++) - '0');
            if (cpu >= 8) continue;
            Arrays.fill(f, 0); fields(s, i, e, 1, f);
            long tot = 0; for (long x : f) tot += x;
            cur[cpu] = new long[]{tot, f[3] + f[4] + f[1]};
        }
        return cur;
    }
    static long[] parseTis(String s) { // time_in_state "freq time" rows -> [f0,t0,f1,t1,...]
        if (s == null) return new long[0];
        long[] v = new long[64], f = new long[2]; int n = 0;
        for (int i = 0, e; i < s.length(); i = e + 1) {
            e = s.indexOf('\n', i); if (e < 0) e = s.length();
            if (fields(s, i, e, 0, f) < 2) continue;
            if (n + 2 > v.length) v = Arrays.copyOf(v, v.length * 2);
            v[n++] = f[0]; v[n++] = f[1];
        }
        return Arrays.copyOf(v, n);
    }
    static void sampleUtil() {
        long[][] cur = parseStat(readSys("/proc/stat"));
        for (Dom d : doms) {
            if (d.gpu) {
                double busy = num(read(KGSL + "gpu_busy_percentage"), 0) / 100.0;
                double fr = num(read(KGSL + "devfreq/cur_freq"), d.f[d.effCap()]);
                d.util = busy * fr / d.f[d.effCap()]; d.obs(busy > 0.02 ? fr : d.f[0], System.currentTimeMillis());
                continue;
            }
            double mx = 0;
            for (int c : d.cpus) {
                if (statLast == null || cur[c] == null || statLast[c] == null) continue;
                long dt = cur[c][0] - statLast[c][0], di = cur[c][1] - statLast[c][1];
                if (dt > 0) mx = Math.max(mx, 1.0 - (double) di / dt);
            }
            // time-weighted average frequency since the last sample
            long[] v = parseTis(readSys(CPUF + d.cpus[0] + "/stats/time_in_state")); double sum = 0, tw = 0; int rows = v.length / 2;
            if (d.tisLast != null && d.tisLast.length == v.length)
                for (int i = 0; i < rows; i++) { long dtt = v[2 * i + 1] - d.tisLast[2 * i + 1]; sum += dtt * (double) v[2 * i]; tw += dtt; }
            d.tisLast = v;
            double avgF = tw > 0 ? sum / tw : num(read(CPUF + d.cpus[0] + "/scaling_cur_freq"), d.f[d.effCap()]);
            d.util = mx * avgF / d.f[d.effCap()]; d.avgF = avgF; d.obs(avgF, System.currentTimeMillis());
        }
        statLast = cur;
    }

    // ---------------- temperatures
    static final List<String> cpuZ = new ArrayList<>(), gpuZ = new ArrayList<>();
    static void findZones() {
        File[] zs = new File("/sys/class/thermal").listFiles();
        if (zs != null) for (File z : zs) {
            String t = read(z + "/type"); if (t == null) continue;
            // CPU = cpu-0-1, the sensor AYN's own menu shows (user 2026-12-11; spikes filtered by the min-of-2 read); GPU = gpuss-* clusters
            if (t.equals("cpu-0-1")) cpuZ.add(z + "/temp"); else if (t.startsWith("gpuss-")) gpuZ.add(z + "/temp");
        }
    }
    static int maxT(List<String> zs) { long m = 0; for (String z : zs) m = Math.max(m, num(read(z), 0)); return (int) (m / 1000); }

    // ---------------- persistent state
    static Properties learn, state, user = new GameProps();
    // Per-game settings inside emulators (user 2026-12-19: a CRT filter set in Mario Kart DS showed in every melonDS / Mupen64 game;
    // only Hz and filters were per game and filters fell back to the emulator-wide value). Every read and write of <pkg>.<k> for a
    // game setting goes to <pkg>#<Game>.<k> while that emulator's game is known (baseKey), with NO fallback to <pkg>.<k>: a game you
    // haven't set has the defaults. <pkg>.<k> is used in the emulator's menus and when the game can't be told. Launch-time settings
    // that Android/the loader read per package stay per package (fg*, fps cap, res, api) and hz has its own per-game keys.
    static final Set<String> GAME_KEYS = new HashSet<>(Arrays.asList("flt", "hdr", "audio", "emuaud", "vol", "led", "ledbri", "bri", "bbri", "sat", "brij", "bria",
        "gyro", "gyrol2", "turbo", "xhair", "pad", "tdp", "cpu", "gpu", "perf", "park", "mem", "fan", "bottom", "views", "vmode"));
    static String gameMap(String k) {
        int d = k.lastIndexOf('.'); if (d <= 0 || !GAME_KEYS.contains(k.substring(d + 1))) return k;
        String pkg = k.substring(0, d); if (pkg.indexOf('#') >= 0 || !EMU.matcher(pkg).find() && !launcher(pkg)) return k; // launchers too (user 2026-12-20: views set in Isaac showed in Megabonk, both DroidDeck)
        String bk; String sk = sKey;
        if (pkg.equals(sPkg) && sk != null) { int f = sk.lastIndexOf("#fg"); bk = f > 0 && f == sk.length() - 4 ? sk.substring(0, f) : sk; }
        else { String g = pkg.equals(vis[0]) ? topGame : null; bk = g == null ? pkg : pkg + "#" + g.replace(' ', '_'); }
        return bk.equals(pkg) ? k : bk + k.substring(d);
    }
    static class GameProps extends Properties {
        GameProps() { } GameProps(Properties p) { if (p != null) putAll(p); }
        @Override public String getProperty(String k) { return super.getProperty(gameMap(k)); }
        @Override public synchronized Object setProperty(String k, String v) { return super.setProperty(gameMap(k), v); }
        @Override public synchronized Object remove(Object k) { return super.remove(k instanceof String ? gameMap((String) k) : k); }
        @Override public synchronized boolean containsKey(Object k) { return super.containsKey(k instanceof String ? gameMap((String) k) : k); }
    }
    static Map<String, String> forced = new HashMap<>();
    static Set<String> home = new HashSet<>(), keepBottom = new HashSet<>(), hands = new HashSet<>(); // hands: a game the governor never tunes (no clocks/Hz/priority), Thor Manager still works
    static long listStamp = -1;
    static void loadLists() {
        long st = new File(D + "/gov_hz.txt").lastModified() + new File(D + "/gov_exclude.txt").lastModified() * 7 + new File(D + "/gov_learn.prop").lastModified() * 13 + new File(D + "/bottom_keep.txt").lastModified() * 17 + new File(D + "/gov_handsoff.txt").lastModified() * 19 + new File(D + "/gov_user.prop").lastModified() * 19;
        if (st == listStamp) return;
        listStamp = st;
        forced.clear(); home.clear(); keepBottom.clear(); hands.clear();
        for (String l : lines(D + "/gov_handsoff.txt")) { l = l.trim(); if (!l.isEmpty() && !l.startsWith("#")) hands.add(l); }
        for (String l : lines(D + "/bottom_keep.txt")) { l = l.trim(); if (!l.isEmpty() && !l.startsWith("#")) keepBottom.add(l); }
        for (String l : lines(D + "/gov_hz.txt")) { String[] kv = l.trim().split("\\s*=\\s*"); if (kv.length == 2 && !l.startsWith("#")) forced.put(kv[0], kv[1]); }
        for (String l : lines(D + "/gov_exclude.txt")) { l = l.trim(); if (!l.isEmpty() && !l.startsWith("#")) home.add(l); }
        learn = props(D + "/gov_learn.prop"); for (Object k : new ArrayList<>(learn.keySet())) if (((String) k).contains(".jump.")) learn.remove(k); /* 6.0: counted with the old jump sizing */ Properties up = props(D + "/gov_user.prop"); if (botMigrate(up)) { save(up, D + "/gov_user.prop"); log("bottom brightness: saved values moved to the panel's own scale"); } user = new GameProps(up);
    }
    // the rate for this game: your Thor Manager game-settings choice, else the Thor Tuner list, else the system rate untouched
    // (never a rate of its own: old learned .hz values and the 60 default switched games the user never set)
    static int wantHz() { String m = hzSrc(sKey, sPkg); hzMode = "default".equals(m) ? "auto" : m; if ("auto".equals(hzMode) && appHz(sPkg)) { hzMode = "app"; return 0; } return "auto".equals(hzMode) ? autoStart(sKey) : hzOf(sKey, sPkg); } // no setting = Auto: its learned rate, else 120 to look once
    static int autoStart(String key) { return "1".equals(learn.getProperty(key + ".t60")) && !"1".equals(learn.getProperty(key + ".t120")) ? 60 : 120; }
    // Peanuts Native asks the panel for the rate its game's frame limit divides evenly (its own setting): the panel range is left open (60-120)
    // and the rate it picked is read from the frames (sample), never written: writing ours fought it and blinked the screens
    static boolean appHz(String pkg) { return PN.equals(pkg); }
    static String hzSrc(String key, String pkg) { String f = pkg == null || !"off".equals(fgRun(pkg)) ? null : user.getProperty(pkg + ".fps"); if ("40".equals(f) || "30".equals(f)) return "cap"; return hzSrc0(key, pkg); } // 30 fps = 60 Hz, 40 fps = 120 Hz
    static String hzSrc0(String key, String pkg) { String u = hzPref(key), f = forced.get(pkg); return "auto".equals(u) ? "auto" : "120".equals(u) || "60".equals(u) ? "set" : "120".equals(f) || "60".equals(f) ? "forced" : "default"; }
    // an app you gave a Hz in Thor Manager / gov_hz.txt: held as a session (Hz + fps shown) even in still menus
    static boolean held(String key, String pkg) { return pkg != null && !"default".equals(hzSrc(key, pkg)); }
    static int idleHz(String top) { if (top != null && launcher(top) && launcherGame(top) == null) return baseHz; // DroidDeck/GameNative/GameHub menus aren't games: their own app-wide rate is never applied there
        return top != null && (hands.contains(top) || "auto".equals(hzSrc(keyOf(top), top)) || "default".equals(hzSrc(keyOf(top), top)) && known(top)) ? curHz : top == null || isHome(top) ? baseHz : hzOf(keyOf(top), top); } // no session: the top app's Hz, not a flip to base
    static int hzOf(String key, String pkg) { String m = hzSrc(key, pkg); if ("cap".equals(m)) return "40".equals(user.getProperty(pkg + ".fps")) ? 120 : 60; if ("auto".equals(m)) return autoStart(key); if ("default".equals(m)) return baseHz; String v = "set".equals(m) ? hzPref(key) : forced.get(pkg); return "120".equals(v) ? 120 : 60; }
    static volatile int reqHz; static volatile String[] reqCfg; static boolean perfMax; static volatile String reqRestart; // Thor Manager taps, done off the UI thread
    static final String[] RES = {"1080", "720", "540", "324"}, RES_F = {"", "0.65", "0.5", "0.3"}; // Android takes 0.3-0.9 in 0.05 steps only
    static final int AUTO = 1; // reqHz/userHz value for Auto
    // Thor Manager sliders (game settings tab): top screen brightness (system screen_brightness 0-255, manual mode) and media
    // volume (STREAM_MUSIC). Set from the touch thread, applied in tick() so binder/shell calls never block the UI.
    static volatile int reqBri = -1, reqVol = -1, reqSat = -1; static final Object slLock = new Object(); // a finger's last value written between the loop's read and its reset was lost (slider at 0, sound at 1)
    static void slReq(int i, int v) { synchronized (slLock) { if (i == 0) reqBri = v; else if (i == 1) reqVol = v; else reqSat = v; } }
    static int[] slTake() { synchronized (slLock) { int[] r = {reqBri, reqVol, reqSat}; reqBri = reqVol = reqSat = -1; return r; } }
    // Volume keys that land on one of our own windows (pause screen, the bottom screen's focus holder). Android's default handling needs a media
    // service this process doesn't have: it threw, and the press was lost while the sound played on (2026-12-26)
    static final java.util.concurrent.ExecutorService volEx = Deck.pool("volkeys"); static boolean volLogged;
    static int volDir(int key) { return key == 24 ? 1 : key == 25 ? -1 : key == 164 ? 101 : 0; } // raise, lower, toggle mute
    static boolean volKey(android.view.KeyEvent e) {
        int d = volDir(e.getKeyCode()); if (d == 0) return false; if (e.getAction() != 0) return true;
        volEx.execute(() -> { try { Object am = audioMgr(); am.getClass().getMethod("adjustStreamVolume", int.class, int.class, int.class).invoke(am, 3, d, 1); if (!volLogged) { volLogged = true; log("volume key on Thor Manager's window: volume " + volGet(false)); } } // 1 = show Android's slider
            catch (Throwable t) { log("volume key: " + (t.getCause() != null ? t.getCause() : t)); int v = volGet(false); if (v >= 0) volSet(d == 101 ? 0 : Math.max(0, Math.min(volGet(true), v + d))); } });
        return true; }
    /** Silence stays silence: a volume put back or applied by itself never turns the sound on again after you turned it all the way down.
     *  now = the volume this moment, saved = the game's own (-1 none), pre = from before the game. -1 = leave it. */
    static int volAuto(boolean start, int now, long saved, long pre) { if (saved < 0) return -1; if (start) return now == 0 && saved > 0 ? -1 : (int) saved; return pre < 0 || now == 0 && saved > 0 ? -1 : (int) pre; }
    // saturation (both screens, SurfaceFlinger color saturation): % where 100 = neutral; Android starts at persist.sys.sf.color_saturation
    static int satDef() { try { return (int) Math.round(Double.parseDouble(sh("getprop persist.sys.sf.color_saturation")) * 100); } catch (Exception e) { return 100; } }
    static int satCur = -1;
    static void satSet(int v) { sh("service call SurfaceFlinger 1022 f " + (v / 100f)); satCur = v; }
    // per game (user 2026-12-11): a slider moved in a game is saved (gov_user.prop <pkg>.bri/.vol/.sat), applied when the game
    // starts, and the values from before the game are put back when it ends
    static final String[] SLK = {"bri", "vol", "sat"}; static String[] preVals; static String preBriMode;
    static void slKeep(int i, int v) { String pkg = sPkg; if (pkg == null) return; user.setProperty(pkg + "." + SLK[i], String.valueOf(v)); save(user, D + "/gov_user.prop"); }
    static void slApply(int i, int v) { if (i == 0) briSet(v); else if (i == 1) volSet(v); else satSet(v); }
    static void slStart(String pkg) {
        if (satCur < 0) satCur = satDef(); // always noted: a slider moved later in this game is put back too
        preVals = new String[]{String.valueOf(briGet()), String.valueOf(volGet(false)), String.valueOf(satCur)}; preBriMode = getSys("screen_brightness_mode");
        // kept in gov.state too: a daemon that dies mid-game puts these back at its next start (memory only = the game's values stayed)
        state.setProperty("slpre", pkg + " " + String.join(" ", preVals) + " " + (preBriMode == null ? "-" : preBriMode)); save(state, D + "/gov.state");
        boolean any = false; for (String k : SLK) any |= user.getProperty(pkg + "." + k) != null; if (!any) return;
        for (int i = 0; i < 3; i++) { long v = num(user.getProperty(pkg + "." + SLK[i]), -1); if (i == 1 && v >= 0 && (v = volAuto(true, volGet(false), v, -1)) < 0) log("the sound is all the way down: " + pkg + "'s own volume not applied"); if (v >= 0) try { slApply(i, (int) v); } catch (Throwable t) { log(SLK[i] + " restore: " + t); } }
        log(pkg + " screen/sound: " + user.getProperty(pkg + ".bri", "-") + " bri, " + user.getProperty(pkg + ".vol", "-") + " vol, " + user.getProperty(pkg + ".sat", "-") + "% sat");
    }
    static void slEnd(String pkg) {
        if (preVals == null) return;
        for (int i = 0; i < 3; i++) { long v = num(preVals[i], -1); if (i == 1) v = volAuto(false, volGet(false), num(user.getProperty(pkg + ".vol"), -1), v); if (v >= 0 && user.getProperty(pkg + "." + SLK[i]) != null) try { slApply(i, (int) v); } catch (Throwable t) { log(SLK[i] + " restore: " + t); } }
        if (preBriMode != null && !preBriMode.equals(getSys("screen_brightness_mode")) && user.getProperty(pkg + ".bri") != null) putSys("screen_brightness_mode", preBriMode);
        preVals = null; preBriMode = null; if (state.remove("slpre") != null) save(state, D + "/gov.state");
    }
    // daemon start: a game's brightness/volume/saturation left set by a daemon that died mid-game go back to the values from before it
    static void slRecover() {
        String r = state.getProperty("slpre"); if (r == null) return; String[] v = r.split(" ");
        if (v.length == 5) { preVals = new String[]{v[1], v[2], v[3]}; preBriMode = "-".equals(v[4]) ? null : v[4]; slEnd(v[0]); log("screen/sound: put back the values from before " + v[0]); }
        else { state.remove("slpre"); save(state, D + "/gov.state"); log("screen/sound: unreadable record dropped: " + r); }
    }
    static Object audioMgr() throws Exception { return ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "audio"); }
    static int volGet(boolean max) {
        if (ctx == null) return -1;
        try { Object am = audioMgr(); return (Integer) am.getClass().getMethod(max ? "getStreamMaxVolume" : "getStreamVolume", int.class).invoke(am, 3); }
        catch (Throwable t) { return -1; }
    }
    static void volSet(int v) {
        try { Object am = audioMgr(); am.getClass().getMethod("setStreamVolume", int.class, int.class, int.class).invoke(am, 3, v, 0); }
        catch (Throwable t) { sh("cmd media_session volume --stream 3 --set " + v); }
    }
    // Thor Keys guard: with bottom_keys on, Thor Keys must stay the keyboard. Android resets the keyboard when the app updates, and
    // other apps (Cocoon) can claim it; tt.sh only set it at boot, so the keyboard silently became the top-screen one.
    static final String KEYS_IME = "dev.claude.thortuner/.KeysIme"; static int keysFixes; static long keysFixAt, keysAt;
    static String getSec(String k) {
        try { String v = setting("GET_secure", k, null); return v == null ? "" : v; }
        catch (Throwable e) { setCall = null; return sh("settings get secure " + k).trim(); }
    }
    static void keysGuard() {
        try {
            // force-stopped while typing (recent apps): nobody cleared the flag and Thor Manager stayed hidden
            if (kbUp && sh("pidof dev.claude.thortuner:keys").trim().isEmpty()) { new File(KB_DIR, "kb_up").delete(); kbSet(false); }
            String cur = getSec("default_input_method").trim(); if (cur.isEmpty() || "null".equals(cur) || cur.equals(KEYS_IME)) return;
            long ms = System.currentTimeMillis(); if (ms - keysFixAt > 600000) keysFixes = 0;
            if (keysFixes >= 5) return; // something keeps taking it back: stop fighting for 10 min
            if (!sh("pm path dev.claude.thortuner").contains("package:")) return;
            write(D + "/ime_prev", cur); // turning Thor Keys off in the app restores this one
            sh("ime enable " + KEYS_IME + "; ime set " + KEYS_IME); keysFixes++; keysFixAt = ms;
            log("keyboard: Thor Keys set again (was " + cur + ")");
        } catch (Throwable t) { log("keyboard guard: " + t); }
    }
    static int briGet() { return (int) num(getSys("screen_brightness"), -1); }
    static void briSet(int v) { if (!"0".equals(getSys("screen_brightness_mode"))) putSys("screen_brightness_mode", "0"); putSys("screen_brightness", String.valueOf(v)); briC = v; briCAt = System.currentTimeMillis(); }
    // bottom screen brightness (user 2026-12-12): Android has no setting for it, so the panel is driven directly (panel1 0-4095, through
    // the panel's own curve, see BOTX). gov_user <pkg>.bbri (in a game) / bbri (no game); brij=1 joins it to the top slider;
    // bria=1 = Auto: both screens come down gently as the Thor heats up (from limit-14 C to 60% at limit-4), before the hard heat dim.
    // Thor Manager's own dim (BL_LOW) still wins while it is dimmed; it lights back up to this value.
    static volatile int reqBot = -1; static int briC = -1; static long briCAt, botPre = -1;
    static String bset(String k) { String g = sPkg != null ? user.getProperty(sPkg + "." + k) : null; return g != null ? g : user.getProperty(k); }
    static String bkey(String k) { return sPkg != null ? sPkg + "." + k : k; }
    static int briCached() { long n = System.currentTimeMillis(); if (briC < 0 || n - briCAt > 1000) { briC = briGet(); briCAt = n; } return briC; }
    // The two panels are not equally bright at the same raw value: AYN's firmware (since 1.0.0.266) sends the top panel raw = brightness (linear) but the
    // bottom one through this curve (read back from panel1 on 1.0.0.377 while setting the display's brightness 0-1). Linear for both made the joined bottom screen
    // twice as bright as the top at half (GitHub issue 5). Full from ~90% up.
    static final double[] BOTX = {0, .05, .08, .1, .125, .15, .175, .2, .25, .3, .35, .4, .45, .5, .55, .6, .65, .7, .75, .8, .85, .9, .905, 1};
    static final int[] BOTY = {18, 18, 25, 34, 50, 71, 97, 129, 212, 319, 453, 613, 804, 1025, 1277, 1562, 1882, 2238, 2631, 3062, 3534, 4046, 4095, 4095};
    static long toRaw(double v) { // slider 1-255 -> panel1; never exactly BL_LOW, that value means "dimmed by Thor Manager"
        double x = Math.max(0, Math.min(1, v / 255)); int i = 1; while (i < BOTX.length - 1 && x > BOTX[i]) i++;
        long r = Math.round(BOTY[i - 1] + (BOTY[i] - BOTY[i - 1]) * (x - BOTX[i - 1]) / (BOTX[i] - BOTX[i - 1])); return r == BL_LOW ? BL_LOW + 1 : r; }
    static int fromRaw(long r) { // panel1 -> slider 1-255
        if (r >= 4095) return 255; if (r <= BOTY[1]) return (int) Math.round(BOTX[1] * 255); int i = 2; while (r > BOTY[i]) i++;
        return (int) Math.round(255 * (BOTX[i - 1] + (BOTX[i] - BOTX[i - 1]) * (r - BOTY[i - 1]) / (double) (BOTY[i] - BOTY[i - 1]))); }
    static int botV() { if (testing) return -1; int v = "1".equals(bset("brij")) ? briCached() : (int) num(bset("bbri"), -1); return v > 0 ? v : -1; } // the bottom's slider value (joined = the top's), -1 = not set
    static long botRaw(double gain) { int v = botV(); return v > 0 ? toRaw(v * gain) : -1; } // heat/Auto dim before the curve: both screens lose the same share of light
    // bottom values saved before 5.9 were linear: the same light on the new scale, once (bbriv=2 = done)
    static boolean botMigrate(Properties p) {
        if (p.getProperty("bbriv") != null) return false; boolean any = false;
        for (String k : p.stringPropertyNames()) if (k.equals("bbri") || k.endsWith(".bbri")) { long v = num(p.getProperty(k), -1); if (v > 0) { p.setProperty(k, String.valueOf(fromRaw(Math.min(4095, Math.max(61, Math.round(v * 4095 / 255.0)))))); any = true; } }
        if (any) p.setProperty("bbriv", "2"); return any; }
    static int botLevel() { int v = botV(); if (v > 0) return v; long c = num(read(BL1), -1); if (c <= 0 || c == BL_LOW) c = bl1Saved(); return c > 0 ? fromRaw(c) : -1; } // 1-255 for the slider; panel dimmed by Thor Manager = the level it goes back to (showed "-")
    static int ledPct() { try { return (int) Math.round(Double.parseDouble(String.valueOf(getSys(LED)).trim()) * 100); } catch (Exception e) { return 100; } } // the app's stick brightness, 0-100
    static String lbDefault(String pkg) { return user.getProperty(pkg + ".ledbri") != null ? "off" : String.valueOf(ledPct()); } // Default pill: back to the app's brightness, or start a per-game value from it
    static boolean briAuto() { return !testing && !"0".equals(bset("bria")); } // v5.5 (user): Auto is the default; only a saved 0 turns it off
    static double autoDim() { if (!briAuto()) return 1; int lim = tempLimit(); return autoK(temp, lim); }
    static double autoK(int t, int lim) { return Math.max(0.6, Math.min(1, 1 - (t - (lim - 14)) * 0.04)); }
    // ---------------- screen filters (user 2026-12-11): per game, gov_user.prop <pkg>.flt, picked in Thor Manager's game settings.
    // Colour = SurfaceFlinger's colour matrix (transact 1015, what Android's colour correction uses): both screens, done by the display
    // hardware, free. Pattern = one static, not-touchable overlay bitmap on the top screen (scanlines, CRT mask, LCD grid, vignette).
    // shortcut: patterns follow screen pixels, not the game's (a 4 px pitch = 270 lines, near 240p); shaders that read the game's pixels
    // would need a screen capture per frame (latency, most of a core), so source-aware CRT/LCD shaders stay in the emulators.
    // 20 looks (user 2026-12-11 asked for the libretro shader set): colour via the SurfaceFlinger matrix, patterns via static overlays at
    // screen pixels. GBA/NDS/PSP colour use Pokefan531's colour shader matrices (libretro glsl-shaders handheld/shaders/color, public
    // domain); aperture, shadow mask, soft CRT, dot, Pocket, Light and VHS are our own takes on the libretro looks of the same names.
    static final String[] FN = {"off", "vivid", "crt", "aperture", "shadow", "softcrt", "scan", "vhs", "lcd", "dot",
        "gb", "pocket", "gblight", "gba", "nds", "psp", "film", "warm", "bw", "sepia"};
    static final String[] FL = {"Off", "Vivid", "CRT", "Aperture", "Shadow", "Soft CRT", "Scanlines", "VHS", "LCD grid", "Dot matrix",
        "Game Boy", "GB Pocket", "GB Light", "GBA colour", "DS colour", "PSP colour", "Film", "Warm", "B&W", "Sepia"};
    // v5.6 bug fix (user): an emulator's filter was saved under the emulator, so every game in it got it. Now per game: <pkg>#<game>.flt
    // when the running game is known inside the emulator (same game key as per-game settings), <pkg>.flt stays the emulator-wide default
    static String fltKey(String pkg) { return pkg == null ? null : pkg.equals(sPkg) && sKey != null ? baseKey(pkg) : pkg.equals(sPkg) || pkg.equals(lookPkg) ? baseKeyLive(pkg) : pkg; } // in a session: the session's game key (same as every other per-game setting)
    static String fltOf(String pkg) { if (pkg == null) return "off"; String k = fltKey(pkg); return user.getProperty(k + ".flt", "off"); } // a known game: its own filter only (no emulator-wide fallback)
    static volatile String fltOn = "off"; static volatile String[] reqFlt; static View fltView, fltBot; static WindowManager fltWm, fltBotWm; static boolean fltBotVis;
    static final float LR = .2126f, LG = .7152f, LB = .0722f; // Rec.709 luma
    // 3x4 affine colour matrices, row-major {r: r g b off, g: ..., b: ...}; m(a, b) = a after b
    static float[] m(float[] a, float[] b) {
        float[] o = new float[12];
        for (int r = 0; r < 3; r++) { for (int c = 0; c < 4; c++) { float v = c == 3 ? a[r * 4 + 3] : 0; for (int k = 0; k < 3; k++) v += a[r * 4 + k] * b[k * 4 + c]; o[r * 4 + c] = v; } }
        return o;
    }
    static float[] diag(float r, float g, float b, float off) { return new float[]{r, 0, 0, off, 0, g, 0, off, 0, 0, b, off}; }
    static float[] sat(float s) { float i = 1 - s; return new float[]{LR * i + s, LG * i, LB * i, 0, LR * i, LG * i + s, LB * i, 0, LR * i, LG * i, LB * i + s, 0}; }
    static float[] con(float k) { return diag(k, k, k, .5f * (1 - k)); }
    static float[] gain(float g) { return diag(g, g, g, 0); }
    static float[] fltMat(String f) { // null = no colour change
        switch (f) {
            case "vivid": return m(con(1.08f), sat(1.45f));
            case "crt": return m(gain(1.12f), m(con(1.06f), sat(1.2f))); // gain makes up for the darkened lines
            case "scan": return m(gain(1.08f), sat(1.1f));
            case "lcd": return m(gain(1.06f), m(diag(1, 1, .96f, 0), sat(.9f)));
            case "gb": return m(con(1.1f), pal(0x0F380F, 0x9BBC0F)); // DMG green
            case "pocket": return m(con(1.08f), pal(0x2A2E26, 0xC5CBB5)); // Pocket: grey-olive, more neutral than the DMG
            case "gblight": return m(con(1.05f), pal(0x00382B, 0x29D9A6)); // Light: teal-green backlight
            // handheld LCD colour (Pokefan531, public domain): rows = output r, g, b; x lum
            case "gba": return gain(.94f, new float[]{.82f, .24f, -.06f, 0, .125f, .665f, .21f, 0, .195f, .075f, .73f, 0});
            case "nds": return gain(.89f, new float[]{.87f, .255f, -.125f, 0, .10f, .645f, .255f, 0, .10f, .17f, .73f, 0});
            case "psp": return new float[]{.98f, .20f, -.18f, 0, .04f, .795f, .165f, 0, .01f, .01f, .98f, 0};
            case "aperture": return m(gain(1.14f), m(con(1.05f), sat(1.15f))); // gain makes up for the grille
            case "shadow": return m(gain(1.16f), m(con(1.04f), sat(1.15f)));
            case "softcrt": return m(gain(1.06f), m(con(1.04f), sat(1.1f)));
            case "vhs": return m(diag(1.03f, 1, .92f, .035f), m(con(.92f), sat(.8f))); // lifted blacks, washed colour, warm
            case "dot": return m(gain(1.12f), sat(.95f));
            case "film": return m(diag(1.04f, 1, .9f, 0), m(diag(.92f, .92f, .92f, .03f), sat(.88f)));
            case "warm": return diag(1, .85f, .62f, 0);
            case "bw": return m(con(1.1f), sat(0));
            case "sepia": return new float[]{.393f, .769f, .189f, 0, .349f, .686f, .168f, 0, .272f, .534f, .131f, 0};
        }
        return null;
    }
    static float[] pal(int dark, int light) { // two-colour palette: dark + luma x (light - dark)
        float[] o = new float[12];
        for (int r = 0; r < 3; r++) { float d = (dark >> (16 - 8 * r) & 255) / 255f, k = (light >> (16 - 8 * r) & 255) / 255f - d; o[r * 4] = k * LR; o[r * 4 + 1] = k * LG; o[r * 4 + 2] = k * LB; o[r * 4 + 3] = d; }
        return o;
    }
    static float[] gain(float g, float[] a) { return m(gain(g), a); }
    static int fltSends; // test count
    static void fltColour(float[] a) { // SurfaceFlinger takes a column-major mat4 (out = M x (r,g,b,1)); n = 0 = identity
        fltSends++; if (sf == null) return; // PC test
        try {
            Class<?> pc = Class.forName("android.os.Parcel"); Object d = pc.getMethod("obtain").invoke(null), r = pc.getMethod("obtain").invoke(null);
            try {
                pc.getMethod("writeInterfaceToken", String.class).invoke(d, "android.ui.ISurfaceComposer");
                pc.getMethod("writeInt", int.class).invoke(d, a == null ? 0 : 1);
                if (a != null) for (int c = 0; c < 4; c++) for (int rw = 0; rw < 4; rw++) pc.getMethod("writeFloat", float.class).invoke(d, rw < 3 ? a[rw * 4 + c] : c == 3 ? 1f : 0f);
                sf.getClass().getMethod("transact", int.class, pc, pc, int.class).invoke(sf, 1015, d, r, 0);
            } finally { pc.getMethod("recycle").invoke(d); pc.getMethod("recycle").invoke(r); }
        } catch (Throwable t) { log("filter colour: " + t); }
    }
    // overlay darkness (0-255, black) at a screen pixel
    static float[] fltAV(String f, int x, int y) { // {pattern darkness 0-1 at this pixel, vignette strength}
        float a = 0, v = 0;
        switch (f) {
            case "crt": a = y % 4 == 3 ? .55f : y % 4 == 2 ? .2f : 0; if (x % 3 == 2) a = 1 - (1 - a) * .78f; v = .35f; break; // scanlines + slot mask
            case "scan": a = y % 3 == 2 ? .5f : 0; break;
            case "lcd": a = x % 4 == 3 || y % 4 == 3 ? .32f : 0; break; // pixel grid
            case "gb": a = x % 4 == 3 || y % 4 == 3 ? .25f : 0; break; // dot matrix
            case "film": v = .5f; break;
            case "aperture": a = x % 3 == 2 ? .45f : 0; if (y % 4 == 3) a = 1 - (1 - a) * .82f; v = .2f; break; // vertical grille + faint lines
            case "shadow": { int xs = x + ((y / 3) % 2) * 2; a = xs % 3 == 2 || y % 3 == 2 ? .4f : 0; v = .25f; break; } // staggered dot triads
            case "softcrt": a = y % 4 == 3 ? .3f : y % 4 == 2 ? .1f : 0; v = .25f; break; // soft graded scanlines
            case "vhs": a = y % 2 == 1 ? .12f : 0; v = .3f; break;
            case "dot": a = x % 4 == 3 || y % 4 == 3 ? .5f : x % 4 == 0 && y % 4 == 0 ? .12f : 0; break; // round-ish dots, wide gaps
            case "pocket": case "gblight": a = x % 4 == 3 || y % 4 == 3 ? .22f : 0; break;
        }
        return new float[]{a, v};
    }
    static int fltPx(String f, int x, int y, int w, int h) { float[] av = fltAV(f, x, y); float a = av[0], v = av[1];
        if (v > 0) { float nx = (x - w / 2f) / (w / 2f), ny = (y - h / 2f) / (h / 2f), d = (float) Math.sqrt((nx * nx + ny * ny) / 2), t = Math.max(0, Math.min(1, (d - .45f) / .55f)); a = 1 - (1 - a) * (1 - v * t * t); }
        return Math.round(a * 255);
    }
    // the pattern as drawing, not a screen-sized bitmap: a 12x12 tile repeated (every pattern's period divides 12) + the vignette as a
    // radial gradient (same maths as fltPx: black layers multiply). Hardware drawn, so the buffer comes out pre-rotated for the portrait
    // panel and the display hardware composites it; the old 1920x1080 software bitmap needed a 90 degree turn the HWC can't do, so the
    // GPU composited it every frame (CRT tanked Roblox) and building it took ~0.5 s on the UI thread (Thor Manager froze).
    static class FltView extends View {
        volatile String f; final int w, h;
        FltView(android.content.Context c, String f, int w, int h) { super(c); this.f = f; this.w = w; this.h = h; }
        void set(String nf) { if (!nf.equals(f)) { f = nf; invalidate(); } }
        protected void onDraw(android.graphics.Canvas c) {
            String f = this.f; int[] t = new int[144]; boolean any = false; float v = 0;
            for (int y = 0; y < 12; y++) for (int x = 0; x < 12; x++) { float[] av = fltAV(f, x, y); v = av[1]; int a = Math.round(av[0] * 255); t[y * 12 + x] = a << 24; any |= a > 0; }
            android.graphics.Paint p = new android.graphics.Paint();
            if (any) { android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888); b.setPixels(t, 0, 12, 0, 0, 12, 12);
                p.setShader(new android.graphics.BitmapShader(b, android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT)); c.drawRect(0, 0, w, h, p); }
            if (v > 0) { int[] col = new int[10]; float[] pos = new float[10]; // d = 0, .45 (clear) then t^2 up to the corners (d = 1)
                for (int k = 1; k < 10; k++) { float tk = (k - 1) / 8f; pos[k] = .45f + .55f * tk; col[k] = Math.round(v * tk * tk * 255) << 24; }
                p.setShader(new android.graphics.RadialGradient(0, 0, (float) Math.sqrt(2), col, pos, android.graphics.Shader.TileMode.CLAMP));
                c.save(); c.translate(w / 2f, h / 2f); c.scale(w / 2f, h / 2f); c.drawRect(-1, -1, 1, 1, p); c.restore(); }
        }
    }
    static void hwAccel(WindowManager.LayoutParams lp) { // hardware drawn: pre-rotated buffer, composited by the display hardware (software windows on the rotated Thor panels go to the GPU every frame)
        lp.flags |= 0x01000000; try { lp.privateFlags |= WindowManager.LayoutParams.class.getField("PRIVATE_FLAG_FORCE_HARDWARE_ACCELERATED").getInt(null); } catch (Throwable t) { } }
    static boolean fltHasPattern(String f) { for (int y = 0; y < 6; y++) for (int x = 0; x < 6; x++) if (fltPx(f, x, y, 9999, 9999) > 0) return true; return "film".equals(f); } // film: vignette only
    static void fltSet(String f) { // tick thread
        if (f == null || fltMat(f) == null && !fltHasPattern(f)) f = "off";
        float[] mx = fltMat(f);
        fltOn = f; colourApply(); final String ff = f; if (ui != null) ui.post(() -> fltOverlay(ff));
    }
    // bottom screen: the pattern only while nothing of ours is there (Thor Manager, Thor Keys, standby), i.e. over the game's own bottom
    // screen (DS games) or the black blank; never over Thor Manager. Checked every tick.
    static boolean fltBotWanted() { return fltBot != null && sbWins.isEmpty() && dash == null && !kbUp && usesBottom(sPkg); } // only over a game's own bottom screen (DS): over the black blank it was an invisible full-screen layer
    // standby face (both screens): no pattern and no filter colour on it; everything comes back on wake. Checked every tick.
    static boolean fltTopVis = true, colourSet, lastSb;
    static void fltSync() {
        boolean sb = !sbWins.isEmpty(), top = !sb;
        if (top != fltTopVis) { fltTopVis = top; ui.post(() -> { if (fltView != null) fltView.setVisibility(sbWins.isEmpty() ? 0 : 4); }); }
        if (sb != lastSb) { lastSb = sb; colourApply(); }
        fltBotSync();
    }
    // the matrix on SurfaceFlinger = HDR curve after the filter's colour; nothing of ours in standby. Identity is only sent to undo our own
    // (it would also wipe Android's night light). gov.state flt = ours is on (cleared on daemon start).
    // Android's own colour matrix (night light, colour inversion, Reduce bright colours) is the same SurfaceFlinger matrix and this build's
    // dump doesn't show it, so ours can't be combined with it: while one is on, Android's wins (ours steps aside, never sending the identity
    // that would wipe it; the pattern overlay stays) and ours comes back within 5 s of it going off (Android then writes identity)
    static long tintAt; static boolean tint;
    static boolean androidTint() {
        long n = System.currentTimeMillis(); if (n - tintAt < 2000 && n >= tintAt) return tint; tintAt = n;
        tint = "1".equals(getSec("night_display_activated").trim()) || "1".equals(getSec("accessibility_display_inversion_enabled").trim()) || "1".equals(getSec("reduce_bright_colors_activated").trim());
        return tint;
    }
    static boolean tintNoted;
    static synchronized void colourApply() {
        boolean t = androidTint(); float[] want = sbWins.isEmpty() && !standby ? colourNow() : null, mx = t ? null : want;
        if (t && want != null && !tintNoted) { tintNoted = true; log("filter colour paused: Android's night light / inversion / Reduce bright colours is on"); note("Night light is on: the filter's colour waits (Android's colours win)"); }
        if (!t) tintNoted = false;
        if (mx == null && !colourSet) return;
        if (mx != null || !t) fltColour(mx); boolean was = colourSet; colourSet = mx != null; // tint on: Android already replaced ours, nothing to send
        if (was != colourSet) { if (colourSet) state.setProperty("flt", "1"); else state.remove("flt"); save(state, D + "/gov.state"); }
    }
    static float[] colourNow() { // filter, then Adaptive HDR's colour (saturation) and black point
        float[] f = fltMat(fltOn); for (float[] x : new float[][]{hdrS > 0.004 ? sat((float) (1 + hdrS)) : null, hdrMat(hdrP, hdrG)}) if (x != null) f = f == null ? x : m(x, f);
        return f;
    }
    // HDR black point: v -> (v - p) / (1 - p). White stays, shadows go deeper: no fog from the raised panel or a highlight's glow
    static float[] hdrMat(double p, double g) { if (p < 0.002 && Math.abs(g - 1) < 0.002) return null; float a = (float) (g / (1 - p)); return diag(a, a, a, (float) (-g * p / (1 - p))); } // v -> g (v - p) / (1 - p)

    // ---------------- Adaptive HDR (user 2026-12-11; was "HDR boost"), per game gov_user.prop <pkg>.hdr = off|low|med|high, Thor Manager > Picture.
    // Local "inverse dimming" on the AMOLED top screen: the panel is driven up to R x your brightness (auto headroom: if you are already
    // near max, the game's normal picture is brought down a little instead) and a smooth 32x18 black mask (bilinear-scaled overlay,
    // composited by the display hardware) takes every normal area back down to your brightness. Areas holding highlights (fire,
    // lights, sky, sparks) lose their mask, so they really are up to R x brighter: per-area, not a whole-screen curve.
    // 12 Hz: capture 64x36 -> per cell peak -> gain, attack ~0.1 s, release ~0.3 s. Big bright areas are limited (like ABL on real HDR
    // screens). The panel level only ramps (~1 s) when HDR starts/stops, so nothing pumps. Off when hot, in standby, outside the game.
    static final String[] HDRN = {"off", "low", "med", "high"}, HDRL = {"Off", "Low", "Medium", "High"}; static final double[] HDRG = {1, 1.8, 2.6, 3.5}, HDRP = {0, 0.02, 0.025, 0.03}, HDRD = {1, 0.7, 0.55, 0.45}, HDRS = {0, 0.12, 0.22, 0.32}; // peak, black point, darkest area level, colour
    static final int MW = 128, MH = 72; static final double MG = 2.2; // shortcut: MG assumes the overlay blends in gamma-encoded space (HWC); tune if midtones shift
    static volatile String hdrOn = "off"; static volatile String[] reqHdr; static volatile double hdrRho = 1, hdrEff = 1, hdrR = 1;
    static double hdrT; static volatile double hdrP, hdrS; static final float[] hdrA = new float[MW * MH]; static volatile View hdrView; static WindowManager hdrWm; static android.graphics.Bitmap hdrBm; static boolean hdrBroken;
    static double[] hdrPlan(double base, double rMax) { // {panel / your brightness, game white / your brightness} at full effect
        // headroom = what the panel has above your brightness. The normal picture gives up at most 15% (only near max brightness) to
        // make some (highlights + bright areas stay at your level, so it reads as contrast, not dimming): was 'keep 80% of the headroom at any brightness' = at max brightness (no HBM, 4095 = 500 nits) everything but
        // highlights at 1/3 light, the grey 'foggy' picture (user 2026-12-12, screencap: whites grey, panel already at max)
        double f = base / 4095, w = base * (1 - 0.4 * f * f), pn = Math.min(4095, w * rMax); // shadows/midtones only: bright areas are held at your level (hdrGain u)
        return new double[]{pn / base, w / base};
    }
    static double maskA(double g, double w, double rho) { return 1 - Math.pow(Math.min(1, g * w / rho), 1 / MG); } // light = panel x (1-a)^MG
    // one area's light vs your brightness: highlights up to R (r = 0..1 how bright), dark areas down to dMin (local contrast, no fog)
    // hi = how bright the area's darkest part is (boost only areas bright all over), peak = its brightest (darken only areas dark all over)
    // hw = highlight weight 0-1, u = your brightness in game-white units: bright areas never drop under it, ABL only trims the boost above
    static double hdrGain(double hw, double peak, double R, double u, double abl, double dMin) {
        double t = Math.max(0, Math.min(1, (0.5 - peak) / 0.35)), dk = t * t * (3 - 2 * t);
        return 1 + (u - 1) * hw + (R - u) * abl * hw - (1 - dMin) * dk;
    }
    static double hiliteW(double peak) { double t = Math.max(0, Math.min(1, (peak - 0.65) / 0.27)); return t * t * (3 - 2 * t); } // cell peak 0-1 -> 0..1; only real highlights (lifting midtones = fog)
    static void hdrWindow(boolean on) { // UI thread
        if (!on) { if (hdrView != null) { try { hdrWm.removeView(hdrView); } catch (Throwable t) { } hdrView = null; } return; }
        if (hdrView != null) return;
        try {
            Object[] dw = displayWin(0); WindowManager wm = (WindowManager) dw[1]; int w = (Integer) dw[2], h = (Integer) dw[3];
            final android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(MW, MH, android.graphics.Bitmap.Config.ARGB_8888); hdrBm = bm;
            final android.graphics.Paint p = new android.graphics.Paint(2); final float sx = w / (float) MW, sy = h / (float) MH; // 2 = FILTER_BITMAP_FLAG: smooth mask
            View v = new View((android.content.Context) dw[0]) { protected void onDraw(android.graphics.Canvas c) { c.scale(sx, sy); c.drawBitmap(bm, 0, 0, p); } };
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, 2015, 8 | 16 | 256 | 512, -3);
            lp.gravity = 48 | 3; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerHDR"); hwAccel(lp);
            wm.addView(v, lp); hdrWm = wm; hdrView = v;
        } catch (Throwable t) { log("hdr overlay: " + t); hdrBroken = true; }
    }
    static volatile double hdrAbl = 1, hdrSc, hdrApl;
    static void shift(float[] v, float[] t, int w, int h, int dx, int dy) { // content moves by (dx, dy) cells, edges clamped
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) t[y * w + x] = v[Math.max(0, Math.min(h - 1, y - dy)) * w + Math.max(0, Math.min(w - 1, x - dx))];
        System.arraycopy(t, 0, v, 0, w * h);
    }
    // global shift of b -> a within +-7 cells (every 2nd cell), {dx, dy, mean abs difference left x1000}; a shift must beat 'no shift' by 10%
    static double sadAt(float[] a, float[] b, int dx, int dy) { double sad = 0; for (int y = 8; y < MH - 8; y += 3) for (int x = 8; x < MW - 8; x += 3) sad += Math.abs(a[y * MW + x] - b[(y - dy) * MW + x - dx]); return sad; }
    static int[] shiftEst(float[] a, float[] b) { // every offset (UI text is too fine for coarse-to-fine), every 3rd cell
        int bx = 0, by = 0, n = 0; double zero = sadAt(a, b, 0, 0), best = zero;
        for (int dy = -7; dy <= 7; dy++) for (int dx = -7; dx <= 7; dx++) { if (dx == 0 && dy == 0) continue; double v = sadAt(a, b, dx, dy); if (v < best) { best = v; bx = dx; by = dy; } }
        if (best > zero * 0.9 - 1e-9) { bx = 0; by = 0; best = zero; } // must beat 'no shift' by 10%
        for (int y = 8; y < MH - 8; y += 3) for (int x = 8; x < MW - 8; x += 3) n++;
        return new int[]{bx, by, (int) Math.round(best / n * 1000)};
    }
    static void mm(float[] v, float[] t, int w, int h, int r, boolean max) { // separable min/max filter in place (t = scratch), (2r+1)^2 window
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float m = v[y * w + x]; for (int k = Math.max(0, x - r); k <= Math.min(w - 1, x + r); k++) m = max ? Math.max(m, v[y * w + k]) : Math.min(m, v[y * w + k]); t[y * w + x] = m; }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float m = t[y * w + x]; for (int k = Math.max(0, y - r); k <= Math.min(h - 1, y + r); k++) m = max ? Math.max(m, t[k * w + x]) : Math.min(m, t[k * w + x]); v[y * w + x] = m; }
    }
    static void blur(float[] v, float[] t, int w, int h, int r) { // separable box blur in place (t = scratch), edges clamped
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = 0; for (int k = -r; k <= r; k++) s += v[y * w + Math.max(0, Math.min(w - 1, x + k))]; t[y * w + x] = s / (2 * r + 1); }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = 0; for (int k = -r; k <= r; k++) s += t[Math.max(0, Math.min(h - 1, y + k)) * w + x]; v[y * w + x] = s / (2 * r + 1); }
    }
    static boolean shiftOk() { float[] b = new float[MW * MH], a = new float[MW * MH], t = new float[MW * MH]; java.util.Random rn = new java.util.Random(7);
        for (int c = 0; c < b.length; c++) b[c] = rn.nextFloat(); System.arraycopy(b, 0, a, 0, b.length); shift(a, t, MW, MH, 3, -2);
        int[] e = shiftEst(a, b), z = shiftEst(b, b); return e[0] == 3 && e[1] == -2 && e[2] == 0 && z[0] == 0 && z[1] == 0 && a[10 * MW + 10] == b[12 * MW + 7]; }
    static boolean mmOk() { float[] v = new float[49], t = new float[49]; v[24] = 1; mm(v, t, 7, 7, 2, true); float[] e = v.clone(); mm(e, t, 7, 7, 2, false); return v[0] == 0 && v[8] == 1 && v[40] == 1 && v[6] == 0 && e[24] == 1 && e[8] == 0; }
    static boolean blurOk() { float[] v = new float[25], t = new float[25]; Arrays.fill(v, 2); v[12] = 27; blur(v, t, 5, 5, 1); return Math.abs(v[12] - 2 - 25 / 9f) < 1e-4 && Math.abs(v[0] - 2) < 1e-4 && v[6] > 2; }
    static volatile Handler hdrUi; // the mask window has its own looper: never queued behind Thor Manager's drawing on the main one
    // ---- Adaptive HDR v2 (v5.6, user: "foggy/blurry, improve it a lot"; known issue 5.5.0). The v1 mask (128x72 black overlay, blurred
    // ~60 px, panel boosted under it) was local dimming without the zones: every highlight carried a lifted halo (blooming = the fog), the
    // mask trailed motion (the blur) and no game restart could fix it because it was the method. v2 has no overlay at all, so nothing can
    // be foggy or soft: the picture stays pixel-sharp and the display hardware does all of it (colour matrix + panel level = no GPU cost).
    //  - brightness is managed by Thor Tuner while HDR is on: your brightness is the reference; at the top of the slider the reference sits
    //    a little under max (HDRREF) so highlights still have somewhere to go. Dark/mixed scenes with highlights: panel up to HDRR x the
    //    reference; very bright scenes: a little under it (ABL, like real HDR screens: no glare, less power)
    //  - tone: a black point that pivots at the shadows (v0): under it deeper, over it the panel boost shows = more contrast, never lifted
    //    blacks. If the panel can't go higher (max), the rest comes from a small matrix gain (HDRC) instead
    //  - colour: vibrance for dull scenes (HDRS), less for already vivid ones
    //  - everything eased (~1 s up, ~2 s down), sampled 8x a second from a 256x144 game-only capture (was 30 Hz + per-cell maths: ~50% of a core)
    // ---- v5.7 scene director (user 2026-12-18: "HDR adapts to the scenes and knows when to lower and raise brightness, so only highlights
    // pop, and darkens dark scenes", all by itself). Auto level (Off by default, user 2026-12-18) picks the strength per scene. Per scene:
    //  - highlights that stand out of a darker scene (lamps, fire, sky, sparks): panel up, pivot = the scene's own typical level (median),
    //    so the scene's body keeps its light (or goes deeper) and only what is brighter than it gets the boost
    //  - dark scene with nothing bright in it: a little darker + deeper blacks (real HDR shows night scenes darker than SDR at max)
    //  - bright scene (snow, menus, daylight): panel down (ABL), less colour push, no glare
    //  - highlights need room: only then does the reference drop under your brightness (near max); a flat scene keeps your level
    static final String[] HDRU = {"off", "auto", "low", "med", "high"}, HDRUL = {"Off", "Auto", "Low", "Medium", "High"}; // Thor Manager choices (HDRN = fixed levels)
    static final double[] HDRR = {1, 1.25, 1.45, 1.7}, HDRREF = {1, 0.94, 0.9, 0.86}, HDRC = {0, 0.04, 0.07, 0.1}, HDRABL = {0, 0.06, 0.1, 0.15},
        HDRPMAX = {0, 0.05, 0.07, 0.09}, HDRDK = {0, 0.05, 0.08, 0.12};
    static volatile double hdrG = 1, hdrRhoWant = 1, hdrHl, hdrLv = 2; static boolean hdrActWas;
    static String hdrOf(String pkg) { String v = pkg == null ? null : user.getProperty(pkg + ".hdr"); return v == null || !Arrays.asList(HDRU).contains(v) ? "off" : v; } // not set = Off (user 2026-12-18)
    static double ss(double t) { t = Math.max(0, Math.min(1, t)); return t * t * (3 - 2 * t); }
    static double lv(double[] a, double L) { L = Math.max(0, Math.min(a.length - 1, L)); int k = (int) Math.min(a.length - 2, Math.floor(L)); return a[k] + (L - k) * (a[k + 1] - a[k]); } // level 1.0-3.0 between the table's steps
    static double autoLv(double apl) { return 3 - 1.5 * ss((apl - 0.25) / 0.4); } // Auto: strong for dark scenes, gentle for bright ones
    // {apl, highlight share, dark share, mean chroma, median, 99th percentile} of a capture (max of r,g,b per pixel = what the panel has to light)
    static double[] hdrStats(int[] px, int w, int h) {
        double sum = 0, col = 0; int hi = 0, dk = 0, n = 0; int[] hist = new int[64];
        for (int y = 0; y < h; y += 2) for (int x = 0; x < w; x += 2) { int q = px[y * w + x], r = q >> 16 & 255, g = q >> 8 & 255, b = q & 255, mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
            sum += mx; col += mx - mn; if (mx > 217) hi++; else if (mx < 46) dk++; hist[mx >> 2]++; n++; }
        if (n == 0) return new double[]{0.5, 0, 0, 0.3, 0.5, 0.5};
        double med = -1, p99 = -1; int acc = 0; for (int k = 0; k < 64; k++) { acc += hist[k]; if (med < 0 && acc * 2 >= n) med = (k * 4 + 2) / 255.0; if (p99 < 0 && acc >= n * 0.99) p99 = (k * 4 + 2) / 255.0; }
        return new double[]{sum / n / 255, hi / (double) n, dk / (double) n, col / n / 255, med, p99};
    }
    // scene -> {panel x reference, black point, matrix gain cap, colour, pivot, highlight weight, max black point}; L = level 1.0-3.0
    static double[] hdrScene(double[] st, double L) {
        double apl = st[0], ap = ss((apl - 0.25) / 0.4), med = st.length > 4 ? st[4] : apl, p99 = st.length > 5 ? st[5] : 1;
        // highlights = a few % of very bright pixels that stand out of the scene's body (an all-white scene has none: it gets ABL instead)
        double hl = Math.min(1, st[1] / 0.02) * ss((0.75 - med) / 0.4) * ss((p99 - med - 0.2) / 0.3);
        double boost = 1 + (lv(HDRR, L) - 1) * hl * (1 - 0.6 * ap), abl = 1 - lv(HDRABL, L) * ss((apl - 0.5) / 0.3);
        double dkS = (1 - hl) * ss((0.2 - med) / 0.14), dim = 1 - lv(HDRDK, L) * dkS; // dark scene, nothing bright: darker and deeper
        double p = lv(HDRP, L) * (0.35 + 0.65 * (1 - ap)) * Math.min(1, 0.3 + st[2] / 0.2) * (1 + dkS);
        double s = lv(HDRS, L) * Math.max(0.5, Math.min(1, (0.45 - st[3]) / 0.3)) * (1 - 0.4 * ss((apl - 0.55) / 0.3));
        double v0 = Math.max(0.08, Math.min(0.32, med * 0.9)); // the scene's body keeps its light; brighter than it = the boost
        return new double[]{boost * abl * dim, p, 1 + lv(HDRC, L) * (1 - Math.min(1, st[1] / 0.1)), s, v0, hl, lv(HDRPMAX, L)};
    }
    // shadow pivot: with a total boost R, v0 keeps its light (R (v0 - p) / (1 - p) = v0); darker goes deeper, brighter gets the boost
    static double hdrPivot(double R, double v0) { return R <= 1 ? 0 : v0 * (R - 1) / (R - v0); }
    static double hdrRcap(double v0, double pmax) { return v0 <= pmax ? 1 : v0 * (1 - pmax) / (v0 - pmax); } // the largest boost whose pivot black point stays <= pmax
    static void hdrLoop() {
        Thread lt = new Thread(() -> { Looper.prepare(); hdrUi = new Handler(Looper.myLooper()); Looper.loop(); }, "hdrui"); lt.setDaemon(true); lt.start();
        double rhoE = 1, pE = 0, gE = 1, sE = 0, v0E = 0.12, hlE = 0, pmE = 0.07, lE = 2;
        while (true) try {
            String on = hdrOn; boolean au = "auto".equals(on); int i = au ? 2 : Arrays.asList(HDRN).indexOf(on);
            boolean act = ctx != null && scrOn && !standby && sbWins.isEmpty() && (sPkg != null || lookPkg != null) && i > 0 && !hdrBroken && heatDim >= 1 && temp < tempLimit() - 8;
            if (hdrView != null && hdrUi != null) hdrUi.post(() -> hdrWindow(false)); // a v1 mask window never stays (live update from v5.5)
            if (i > 0 && act != hdrActWas) { hdrActWas = act; log("hdr " + on + (act ? ": on" : ": waiting (" + (!scrOn ? "screen off" : standby || !sbWins.isEmpty() ? "standby" : sPkg == null && lookPkg == null ? "no game" : heatDim < 1 || temp >= tempLimit() - 8 ? "hot " + temp + "C" : hdrBroken ? "broken" : "?") + ")")); } else if (i <= 0) hdrActWas = false;
            if (!act && hdrT <= 0) { if (hdrP != 0 || hdrS != 0 || hdrG != 1) { hdrP = 0; hdrS = 0; hdrG = 1; colourApply(); } if (hdrRho != 1) { hdrRho = 1; hdrRhoWant = 1; dimPanel(0, BL0); } hdrR = 1; hdrHl = 0; rhoE = 1; pE = 0; gE = 1; sE = 0; hlE = 0; v0E = 0.12; Thread.sleep(300); continue; }
            long t0 = System.currentTimeMillis();
            hdrT = act ? Math.min(1, hdrT + 0.06) : Math.max(0, hdrT - 0.15); // ~2 s in, ~0.8 s out
            int[] px = act ? capture(0) : null;
            if (px != null) { double[] st = hdrStats(px, CW, CH); if (au) lE += (autoLv(st[0]) - lE) * 0.08; double Lf = au ? lE : i; double[] sc = hdrScene(st, Lf); hdrApl = st[0]; hdrSc = st[1]; hdrLv = Lf;
                rhoE += (sc[0] - rhoE) * (sc[0] > rhoE ? 0.15 : 0.07); pE += (sc[1] - pE) * 0.1; gE += (sc[2] - gE) * 0.1; sE += (sc[3] - sE) * 0.1;
                v0E += (sc[4] - v0E) * 0.1; hlE += (sc[5] - hlE) * (sc[5] > hlE ? 0.15 : 0.05); pmE += (sc[6] - pmE) * 0.1; hdrHl = hlE; }
            double base = blB[0] > 0 ? blB[0] : num(read(BL0), 2000); if (base <= 0) { Thread.sleep(300); continue; }
            double Lf = au ? lE : i, refC = Math.min(1, 4095 * lv(HDRREF, Lf) / base), ref = 1 - (1 - refC) * hlE; // near max the reference drops only while highlights need room
            double rc = hdrRcap(v0E, pmE); // more boost than the black point can hold back would lift the scene's body too, not just its highlights
            double want = 1 + (ref * Math.min(rhoE, rc) - 1) * hdrT; hdrRhoWant = want; hdrRho = want; dimPanel(0, BL0);
            double got = hdrEff > 0 ? hdrEff : 1, rf = Math.max(0.05, ref * hdrT + (1 - hdrT)), g = Math.max(1, Math.min(Math.min(1 + (gE - 1) * hdrT, want / Math.max(0.05, got)), rc * rf / Math.max(0.05, got))); // panel at max: the matrix gives the rest (small)
            double R = got * g / rf, np = Math.max(pE * hdrT, Math.min(pmE, hdrPivot(R, v0E)) * hdrT), ns = sE * hdrT; hdrR = R;
            if (Math.abs(np - hdrP) > 0.001 || Math.abs(g - hdrG) > 0.002 || Math.abs(ns - hdrS) > 0.004 || np < 0.001 && hdrP != 0) { hdrP = np < 0.001 ? 0 : np; hdrG = g; hdrS = ns < 0.004 ? 0 : ns; colourApply(); }
            Thread.sleep(Math.max(2, 125 - (System.currentTimeMillis() - t0)));
        } catch (Throwable t) { log("hdr: " + (t instanceof InvocationTargetException ? t.getCause() : t)); try { Thread.sleep(30000); } catch (InterruptedException e) { } }
    }
    static void fltBotSync() { boolean w = fltBotWanted(); if (w != fltBotVis && fltBot != null) { fltBotVis = w; ui.post(() -> { if (fltBot != null) fltBot.setVisibility(fltBotWanted() ? 0 : 4); }); } }
    static void fltOverlay(String f) { long t0 = System.currentTimeMillis(); try { fltOverlay0(f); } finally { log("filter overlay " + f + ": " + (System.currentTimeMillis() - t0) + " ms on the UI thread"); } }
    static void fltOverlay0(String f) { // UI thread: pattern windows (top screen, bottom screen); a change of pattern just redraws them
        if (!fltHasPattern(f)) {
            if (fltView != null) { try { fltWm.removeView(fltView); } catch (Throwable t) { } fltView = null; }
            if (fltBot != null) { try { fltBotWm.removeView(fltBot); } catch (Throwable t) { } fltBot = null; fltBotVis = false; }
            return; }
        if (fltView instanceof FltView) { ((FltView) fltView).set(f); if (fltBot instanceof FltView) ((FltView) fltBot).set(f); return; }
        View v = fltWindow(f, 0); if (v != null) { fltView = v; fltWm = fltLastWm; fltTopVis = sbWins.isEmpty(); v.setVisibility(fltTopVis ? 0 : 4); }
        int bd = bottomDisplay(); if (bd > 0) { v = fltWindow(f, bd); if (v != null) { fltBot = v; fltBotWm = fltLastWm; fltBotVis = fltBotWanted(); v.setVisibility(fltBotVis ? 0 : 4); } }
    }
    static WindowManager fltLastWm;
    // Hz lock (2026-12-19): min/peak_refresh_rate are weak on this build: SurfaceFlinger's content detection picks any rate under the
    // peak (PPSSPP at 30 fps ran 60 Hz with min = peak = 120) and a game held at 60 can't show it wants more. The topmost window that
    // asks for a refresh range wins in WindowManager (RefreshRatePolicy -> DisplayModeDirector app-request vote, which IS in the
    // primary range), so a 1x1 invisible overlay of ours on the top screen asks for exactly the rate we decide. 0 = no request.
    static View hzV; static WindowManager hzWm; static volatile float hzLockRate = -1; static int[] hzModes = new int[2]; // mode ids: [60 Hz, 120 Hz]
    static void hzModesInit() { if (hzModes[0] != 0 || ctx == null) return;
        try { Object dm = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "display"); Object d0 = dm.getClass().getMethod("getDisplay", int.class).invoke(dm, 0);
            Object cur = d0.getClass().getMethod("getMode").invoke(d0); int cw = (Integer) cur.getClass().getMethod("getPhysicalWidth").invoke(cur);
            for (Object m : (Object[]) d0.getClass().getMethod("getSupportedModes").invoke(d0)) { if ((Integer) m.getClass().getMethod("getPhysicalWidth").invoke(m) != cw) continue;
                float r = (Float) m.getClass().getMethod("getRefreshRate").invoke(m); int id = (Integer) m.getClass().getMethod("getModeId").invoke(m); if (Math.abs(r - 60) < 2) hzModes[0] = id; else if (Math.abs(r - 120) < 2) hzModes[1] = id; }
        } catch (Throwable t) { } }
    static void hzLock(float rate) {
        if (rate == hzLockRate || testing) return; hzLockRate = rate; hzLockAt = System.currentTimeMillis();
        ui.post(() -> { try {
            if (rate <= 0) { if (hzV != null) { try { hzWm.removeView(hzV); } catch (Throwable t) { } hzV = null; } log("hz lock: off"); return; }
            hzModesInit();
            boolean add = hzV == null; WindowManager.LayoutParams lp;
            if (add) { Object[] dw = displayWin(0); hzWm = (WindowManager) dw[1]; hzV = new View((android.content.Context) dw[0]);
                lp = new WindowManager.LayoutParams(1, 1, 2015, 8 | 16 | 256 | 512, -3); lp.gravity = 48 | 3; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerHz"); hwAccel(lp); }
            else lp = (WindowManager.LayoutParams) hzV.getLayoutParams();
            int mid = hzModes[rate > 90 ? 1 : 0]; lp.getClass().getField("preferredRefreshRate").setFloat(lp, rate); if (mid > 0) lp.getClass().getField("preferredDisplayModeId").setInt(lp, mid);
            for (String fn : new String[]{"preferredMinDisplayRefreshRate", "preferredMaxDisplayRefreshRate"}) try { lp.getClass().getField(fn).setFloat(lp, rate); } catch (Throwable t) { }
            if (add) { hzV.setBackgroundColor(0x01000000); hzWm.addView(hzV, lp); ui.postDelayed(hzKeep, 300); } else hzWm.updateViewLayout(hzV, lp);
            log("hz lock: " + Math.round(rate) + " Hz (mode " + mid + ")");
        } catch (Throwable t) { log("hz lock: " + t); hzLockRate = -1; } });
    }
    // WindowManager ignores refresh requests from overlay windows on this build (only app windows reach DisplayModeDirector), so the
    // lock is the layer's own frame-rate vote (Surface.setFrameRate, what games/video use): SurfaceFlinger honours it from any visible
    // layer. A vote counts only while the layer updates, so the 1x1 view redraws every 2 s (1 px, hardware drawn) while locked. Tested 2026-12-19: PPSSPP at 30 fps,
    // 60 Hz with min = peak = 120 -> lock 120 = panel 120 (vote list: APP_REQUEST_REFRESH_RATE_RANGE 120-120, switching off); lock 60 = 60.
    static final Runnable hzKeep = new Runnable() { public void run() { View v = hzV; float r = hzLockRate; if (v == null || r <= 0) return;
        try { Object vri = View.class.getMethod("getViewRootImpl").invoke(v); java.lang.reflect.Field f = vri.getClass().getDeclaredField("mSurface"); f.setAccessible(true); Object sf0 = f.get(vri);
            if (sf0 != null && (Boolean) sf0.getClass().getMethod("isValid").invoke(sf0)) sf0.getClass().getMethod("setFrameRate", float.class, int.class).invoke(sf0, r, 0); } catch (Throwable t) { if (!hzKeepErr) { hzKeepErr = true; log("hz lock vote: " + t); } }
        v.invalidate(); ui.postDelayed(this, 2000); } };
    static boolean hzKeepErr;
    static View fltWindow(String f, int disp) {
        try {
            Object[] dw = displayWin(disp); WindowManager wm = (WindowManager) dw[1]; int w = (Integer) dw[2], h = (Integer) dw[3];
            View v = new FltView((android.content.Context) dw[0], f, w, h);
            // secure system overlay (above apps and bars) + trusted: touches go through to the game; not touchable, not focusable
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, 2015, 8 | 16 | 256 | 512, -3);
            lp.gravity = 48 | 3; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerFilter" + disp); hwAccel(lp);
            v.setVisibility(4); wm.addView(v, lp); fltLastWm = wm; return v;
        } catch (Throwable t) { log("filter overlay on display " + disp + ": " + t); return null; }
    }
    // time left on battery (or to full while charging): remaining uAh / current smoothed over ~1 min (samples every ~2 s), so it
    // follows the game being played rather than the kernel's long-term average (time_to_empty_avg)
    static double curEma = -1; static String curDir = "";
    static String battLeft(String chg, long cc, long cf, long uA) {
        String dir = chg == null ? "" : chg.trim(); if (!dir.equals(curDir)) { curDir = dir; curEma = -1; }
        if (uA <= 0 || cc <= 0) return "";
        curEma = curEma < 0 ? uA : curEma + (uA - curEma) * 0.03;
        if (curEma < 30000) return ""; // under 30 mA: idle reading, no useful estimate
        double h; if (dir.startsWith("Discharging")) h = cc / curEma; else if (dir.startsWith("Charging") && cf > cc) h = (cf - cc) / curEma; else return "";
        int m = (int) Math.round(h * 60); if (m > 99 * 60) return "";
        String t = m >= 60 ? m / 60 + "h " + m % 60 + "m" : m + "m";
        return dir.startsWith("Charging") ? " \u00b7 full in " + t : " \u00b7 " + t + " left";
    }
    static void userHz(int hz) {
        if (sPkg == null) return;
        if (learn.remove(sKey + ".fghz") != null) save(learn, D + "/gov_learn.prop"); // the user's own Hz now, frame generation stops choosing
        if (hz == AUTO) { user.setProperty(sKey + ".hz", "auto"); save(user, D + "/gov_user.prop"); hzMode = appHz(sPkg) ? "app" : "auto"; autoReset(System.currentTimeMillis()); learn.remove(sKey + ".t60"); learn.remove(sKey + ".t120"); learn.remove(sKey + ".noq"); save(learn, D + "/gov_learn.prop"); setHz(appHz(sPkg) ? 0 : 120); // picked Auto again: one new look (from 120)
            changedAt = System.currentTimeMillis(); log(sKey + " set to Auto Hz in Thor Manager"); osd(nameOf(sPkg) + ": Auto Hz (saved for this game)"); return; }
        user.setProperty(sKey + ".hz", String.valueOf(hz)); save(user, D + "/gov_user.prop"); hzMode = "set";
        changedAt = System.currentTimeMillis(); log(sKey + " set to " + hz + " Hz in Thor Manager"); osd(nameOf(sPkg) + ": " + hz + " Hz (saved for this game)");
        if (hz != curHz) { setHz(hz); target = capT(hz); settle = 8; fpsHist.clear(); initCaps(sKey, hz); }
    }
    // Adaptive Auto Hz (2026-12-19, user: "know 100% what Hz to use and when", and follow in-game setting changes). Decided from the
    // game layer's exact present times (SurfaceFlinger --latency: actual present + queue time per frame), not from averaged fps:
    //  - at 120 Hz: every frame on every 2nd refresh (<= 3% one-refresh gaps, >= 90% two-refresh gaps) for 1 s = a 60 fps game -> 60 Hz
    //  - at 60 Hz: every refresh used AND frames waiting in the queue (median queued->shown >= 1.4 refreshes) = the game draws faster
    //    than 60 and is held back -> 120 Hz; also when the layer asks Android for more than 65 fps (setFrameRate, e.g. Swappy/Unity)
    //  - at 60 Hz a game that dropped to locked 30 right after leaving 120 (swap interval 2) goes back to 120 and stays there 10 min
    //  - frames from before a switch are ignored; 3 switches in 90 s = unsure -> 120 held 2 min (120 never hurts smoothness)
    // The last decided rate per game is learned (.t60 / .t120) so a known game starts at the right rate. Loading, menus at low fps and
    // still pictures vote nothing (rate kept).
    static long autoAt; static final boolean autoProbe = false;
    static int hzVote; static long hzVoteAt, hzHoldUntil, no60Until, hzSwAt60, hzSetNs, voteAt; static int preFps, layerFps, appReq, panelHz; static long reqAt; static boolean hzFollow; static final ArrayDeque<Long> hzSws = new ArrayDeque<>();
    static void autoReset(long ms) { autoAt = ms; qProbeAt = 0; j60At = 0; hzVote = 0; hzVoteAt = 0; hzHoldUntil = 0; no60Until = 0; hzSws.clear(); layerFps = 0; voteAt = 0; appReq = 0; reqAt = 0; hzFollow = false; }
    static String hzWhy = "";
    // The queue rule can't tell "draws faster than 60" from an emulator that keeps 2-3 frames queued at exactly 60 (mupen64plus
    // Banjo-Tooie 2026-12-19: 120 -> 60 -> 120 "frames wait 35 ms" -> 3 switches -> 120 held). So a queue-rule switch to 120 is a
    // probe: still every 2nd refresh at 120 within 30 s = it was buffering; back to 60 at once and the queue rule is off for that
    // game (learned .noq). Its own rate requests (setFrameRate / preferred mode) still lift it to 120.
    static long qProbeAt, j60At;
    static int hzLook(long ms, long now) { // the rate to switch to, 0 = stay
        // 1) the game's own request (its window's preferred mode / rate range on display 0, what its fps setting picks): followed exactly.
        //    Seen 2026-12-19: Brawl Stars asked for 60 itself and that outranks min_refresh_rate=120: the panel ran 60 while we said 120.
        //    While it asks, the range is opened (60-120) so the game gets what it asks for both ways with no writes from us.
        if (testFrames == null && ms - reqAt > 2000) { reqAt = ms; appReq = appReqHz(); }
        if (appReq > 0) { if (!hzFollow) { hzFollow = true; log(sKey + " asks for " + appReq + " Hz itself: following the game"); }
            if (appReq != curHz) { hzWhy = "the game asks for " + appReq + " Hz itself"; return appReq; } return 0; }
        if (hzFollow) { hzFollow = false; log(sKey + " stopped asking for a rate: Auto watches its frames again"); hzSetNs = System.nanoTime(); hzVote = 0; return 0; }
        long[] t = frames; long[] q = lats; long P = vsync; int real = panelHz > 0 ? panelHz : curHz; // 2) cadence on the rate the panel really runs
        int v = 0; String why = "";
        if (t != null && q != null && t.length >= 24 && q.length == t.length && P > 0 && !still(ms)) {
            int n = t.length, e = n - 1; long end = t[e], from = Math.max(end - 1_200_000_000L, hzSetNs + 300_000_000L); // 1.2 s, after the last switch
            int a = e; while (a > 0 && t[a - 1] >= from) a--;
            int cnt = e - a;
            if (cnt >= 20 && now - end < 400_000_000L) {
                int one = 0, two = 0, three = 0, four = 0; long[] lq = new long[cnt + 1];
                for (int i = a + 1; i <= e; i++) { double d = (t[i] - t[i - 1]) / (double) P; if (d < 1.5) one++; else if (d < 2.5) two++; else if (d < 3.5) three++; else if (d < 4.5) four++; }
                for (int i = a; i <= e; i++) lq[i - a] = q[i];
                Arrays.sort(lq); long med = lq[lq.length / 2]; int f = (int) Math.round(cnt * 1e9 / Math.max(1, end - t[a]));
                if (real >= 120) {
                    if (one <= cnt * 0.03 && two + four >= cnt * 0.90 && ms >= no60Until) { v = 60; why = "every frame on every " + (two >= four ? "2nd" : "4th") + " refresh (" + f + " fps): 60 Hz shows it the same"; } // 30 fps = every 4th at 120, every 2nd at 60; 40 fps (every 3rd) keeps 120
                    // 60 fps paced off the 120 Hz grid (emulators pace by audio: mupen64plus Banjo-Tooie 2026-12-19 had 20% 1-refresh,
                    // 60% 2-refresh, 19% 3-refresh gaps = 8/17/25 ms frame times, and the strict rule above never fired): held 5 s -> 60 Hz,
                    // where every frame gets one refresh
                    boolean j60 = f >= 58 && f <= 62 && one + two + three >= cnt * 0.97 && Math.abs(one - three) <= cnt * 0.08 && one + three > cnt * 0.03;
                    if (!j60) j60At = 0; else if (j60At == 0) j60At = ms;
                    if (v == 0 && j60 && ms - j60At >= 5000 && ms >= no60Until) { v = 60; why = "60 fps paced unevenly at 120 Hz (" + Math.round(one * 100.0 / cnt) + "% 1-refresh, " + Math.round(three * 100.0 / cnt) + "% 3-refresh gaps): 60 Hz gives every frame one refresh"; }
                    if (f >= 50) preFps = f;
                    if (v == 60 && qProbeAt > 0 && ms - qProbeAt < 30000) why = "still every 2nd refresh at 120 (" + f + " fps): the queue was its buffering, not more frames";
                } else if (real == 60) {
                    if (one >= cnt * 0.95 && med >= 1.4 * P && !"1".equals(learn.getProperty(sKey + ".noq"))) { v = 120; why = "draws faster than 60 (frames wait " + Math.round(med / 1e6) + " ms in the queue)"; }
                    else if (two >= cnt * 0.90 && f <= 33 && preFps >= 55 && ms - hzSwAt60 < 20000) { v = 120; no60Until = ms + 600000; why = "halved to " + f + " fps at 60 Hz (draws every 2nd refresh)"; }
                }
            }
        }
        if (v == 0 && real == 60 && testFrames == null && sLayer != null) { // the layer's own frame-rate request, every 3 s (full SurfaceFlinger dump)
            if (ms - voteAt > 3000) { voteAt = ms; layerFps = layerVote(sLayer); }
            if (layerFps > 65) { v = 120; why = "asks Android for " + layerFps + " fps"; }
        }
        if (v != hzVote) { hzVote = v; hzVoteAt = ms; hzWhy = why; return 0; }
        boolean qBack = v == 60 && qProbeAt > 0 && ms - qProbeAt < 30000;
        if (v == 0 || v == curHz || ms - hzVoteAt < 800 || ms < hzHoldUntil && v == 60 && !qBack) return 0;
        if (qBack) { learn.setProperty(sKey + ".noq", "1"); save(learn, D + "/gov_learn.prop"); hzSws.clear(); hzHoldUntil = 0; log(sKey + " queue check off for this game: it buffers frames at 60"); }
        qProbeAt = 0; hzWhy = why; return v;
    }
    static int layerVote(String layer) { // "Frame Rate (Explicit)" column of the layer's HWC row: "120.00 Hz Default ..." or blank
        try { String d = dump(sf); int i = d.indexOf("\n " + layer + "\n"); if (i < 0) return 0; int j = d.indexOf('\n', i + layer.length() + 3); if (j < 0) return 0; int k = d.indexOf('\n', j + 1); String row = d.substring(j + 1, k < 0 ? d.length() : k);
            Matcher m = Pattern.compile("(\\d+(?:\\.\\d+)?) Hz").matcher(row); return m.find() ? (int) Math.round(Double.parseDouble(m.group(1))) : 0; } catch (Throwable x) { return 0; }
    }
    // the game's own refresh request, from its window attributes (our lock window is the top requester, so DisplayModeDirector's
    // AppRequestObserver shows ours): preferredDisplayMode id, else preferredRefreshRate, else the preferred min/max range. 0 = none
    static final Pattern WA_MODE = Pattern.compile("preferredDisplayMode=(\\d+)"), WA_RATE = Pattern.compile("preferredRefreshRate=([\\d.]+)"),
        WA_MIN = Pattern.compile("preferredMinDisplayRefreshRate=([\\d.]+)"), WA_MAX = Pattern.compile("preferredMaxDisplayRefreshRate=([\\d.]+)");
    static int appReqHz() { String pkg = sPkg; if (pkg == null || wms == null) return 0;
        try { hzModesInit(); String d = dump(wms, "windows"); int i = 0;
            while ((i = d.indexOf("Window{", i)) >= 0) { int e = d.indexOf('\n', i); if (e < 0) break; String head = d.substring(i, e); i = e;
                if (!head.contains(" " + pkg + "/") && !head.endsWith(" " + pkg + "}:")) continue;
                int a2 = d.indexOf("mAttrs={", i); if (a2 < 0 || a2 - i > 300) continue; int b2 = d.indexOf('\n', a2); String at = d.substring(a2, b2 < 0 ? d.length() : b2);
                Matcher m = WA_MODE.matcher(at); if (m.find()) { int id = Integer.parseInt(m.group(1)); if (id == hzModes[1]) return 120; if (id == hzModes[0]) return 60; }
                m = WA_RATE.matcher(at); if (m.find()) { double f = Double.parseDouble(m.group(1)); if (f > 90) return 120; if (f > 50) return 60; }
                Matcher mn = WA_MIN.matcher(at), mx = WA_MAX.matcher(at); double lo = mn.find() ? Double.parseDouble(mn.group(1)) : 0, hi = mx.find() ? Double.parseDouble(mx.group(1)) : 0;
                if (lo >= 90) return 120; if (hi > 0 && hi <= 61) return 60; }
        } catch (Throwable x) { } return 0;
    }
    static void autoSwitch(int hz, long ms) {
        while (!hzSws.isEmpty() && ms - hzSws.peekFirst() > 90000) hzSws.removeFirst(); hzSws.addLast(ms);
        if (hzSws.size() >= 3 && hz == 60 && !hzFollow) { hzHoldUntil = ms + 120000; log(sKey + " Hz switched 3 times in 90 s: 120 Hz held 2 min"); hzVote = 0; return; }
        log(sKey + " auto " + curHz + " -> " + hz + " Hz: " + hzWhy);
        if (hz == 60) hzSwAt60 = ms;
        qProbeAt = hz == 120 && hzWhy.startsWith("draws faster") ? ms : 0;
        learn.remove(sKey + (hz == 60 ? ".t120" : ".t60")); learn.setProperty(sKey + (hz == 60 ? ".t60" : ".t120"), "1"); save(learn, D + "/gov_learn.prop"); // known game starts here next time
        setHz(hz); target = capT(hz); settle = 8; fpsHist.clear(); initCaps(sKey, hz); autoAt = changedAt = ms; hzVote = 0;
        hzSetNs = (testFrames != null ? testNow : System.nanoTime()) + 1_500_000_000L; // the write lands ~1.5 s later (applyHz): older frames are the old rate
    }
    static long testNow;
    // Game settings tab: Android's per-game GameManager overlay (render downscale + frame-rate override), set as root.
    // Works for OpenGL and Vulkan games alike (verified Brawl GL 540x960, Warframe Vulkan 960x528 and 31 fps at 30);
    // read by Android when the game starts, so a change needs a restart.
    static String cfgStr(String pkg) { String f = user.getProperty(pkg + ".fps", "off"); String g = user.getProperty(pkg + ".fg", "off");
        return user.getProperty(pkg + ".res", "1080") + "p" + ("off".equals(f) ? "" : ", " + f + " fps cap") + ("off".equals(g) ? "" : ", frame gen " + g + "x " + user.getProperty(pkg + ".fgq", "max") + " " + user.getProperty(pkg + ".fge", "auto")); }
    static final String[] FGV = {"off", "2", "3", "4"}, FGQ = {"max", "bal", "eco"};
    static Boolean zyg; // Zygisk only changes with a reboot
    static boolean zygiskOn() { if (zyg == null) zyg = sh("getprop ro.dalvik.vm.native.bridge").contains("zygisk"); return zyg; }
    static final String[] FG_DLL = {D + "/Lossless.dll", "/data/media/0/Download/Lossless.dll", "/data/media/0/Lossless.dll"}; // same list as tools/thorfg/thorfg.cpp
    static String fgDll() { for (String f : FG_DLL) if (new File(f).length() > 1 << 20) return f; return null; }
    static final Map<String, String> launchedCfg = new HashMap<>(); // what the running game started with
    static void userCfg(String pkg, String key, String val) {
        user.setProperty(pkg + "." + key, val); save(user, D + "/gov_user.prop"); changedAt = System.currentTimeMillis();
        overlay(pkg); log(pkg + " game settings " + cfgStr(pkg)); osd(appName(pkg) + ": " + val + "p, restart the game to apply");
    }
    static void overlay(String pkg) {
        int ri = Math.max(0, Arrays.asList(RES).indexOf(user.getProperty(pkg + ".res", "1080")));
        String kv = ri > 0 ? "downscaleFactor=" + RES_F[ri] : "", fc = "off".equals(user.getProperty(pkg + ".fg", "off")) ? user.getProperty(pkg + ".fps", "off") : "off"; // FG: the screen rate paces it, a cap would cap the generated frames
        if (!"off".equals(fc)) kv += (kv.isEmpty() ? "" : ",") + "fps=" + fc; // Android's frame-rate override, read at launch
        if (kv.isEmpty()) sh("cmd game reset " + pkg + "; device_config delete game_overlay " + pkg);
        else sh("device_config put game_overlay " + pkg + " mode=2," + kv + ":mode=3," + kv + "; cmd game mode performance " + pkg);
    }
    // Game settings tab rows: key, title, what it works with, values, labels. hz is per game (emulators: per ROM)
    static final String[] SK = {"hz", "res", "perf"};
    static final String[] ST = {"Refresh rate = FPS limit", "Render resolution", "Clocks"};
    static final String[] SN = {"Live. Auto: 60, 120 while the game runs faster", "This game, OpenGL + Vulkan, on restart", "This game, live. Auto = lowest that hold fps, System = Odin High mode decides"};
    static final String[][] SV = {{"auto", "60", "120"}, RES, {"auto", "max", "system"}};
    static final String[][] SL = {{"Auto", "60 Hz / 60 fps", "120 Hz / 120 fps"}, {"1080p", "720p", "540p", "324p"}, {"Auto", "Max", "System"}};
    static String ug(String pkg, String k) { // a game's setting, or the row's first value
        if ("hz".equals(k)) { if (pkg == null) return "60"; String key = pkg.equals(sPkg) ? sKey : pkg; return "auto".equals(hzSrc(key, pkg)) || "default".equals(hzSrc(key, pkg)) ? "auto" : String.valueOf(hzOf(key, pkg)); }
        for (int i = 0; i < SK.length; i++) if (SK[i].equals(k)) return pkg == null ? SV[i][0] : user.getProperty(pkg + "." + k, SV[i][0]);
        return null;
    }
    static void userSet(String pkg, String k, String v) {
        if ("res".equals(k)) { userCfg(pkg, k, v); return; }
        user.setProperty(pkg + "." + k, v); save(user, D + "/gov_user.prop"); changedAt = System.currentTimeMillis();
        int i = Arrays.asList(SK).indexOf(k), j = Arrays.asList(SV[i]).indexOf(v);
        log(pkg + " " + k + "=" + v); osd(appName(pkg) + ": " + ST[i] + " " + SL[i][j]);
    }
    // Do not disturb: always on (user's choice); re-applied every 5 min in case something switched it off
    static long dndAt;
    static void dndOn() { if (!"0".equals(getGlob("zen_mode"))) return; sh("cmd notification set_dnd priority"); log("do not disturb on"); }
    // PPSSPP asks Android for a 60 Hz mode by default (ppsspp.ini AndroidFramerateMode: 0 Default, 1 Request 60 Hz, 2 Force 60Hz; Core/Config.cpp),
    // and an app's mode request outranks min/peak_refresh_rate: frame gen past 60 fps needs it at Default. Only while PPSSPP is closed (it rewrites the ini on exit).
    static String ppssppIni(String pkg) {
        return memDir(read("/data/data/" + pkg + "/files/memstick_dir.txt")) + "/PSP/SYSTEM/ppsspp.ini"; }
    static String memDir(String m) { String dir = "/storage/emulated/0"; // memstick_dir.txt: a SAF tree URI or a plain path
        if (m != null && m.contains("primary%3A")) try { String t = m.substring(m.indexOf("primary%3A") + 10); int e = t.indexOf('/'); dir += "/" + java.net.URLDecoder.decode(e < 0 ? t : t.substring(0, e), "UTF-8"); } catch (Exception x) { }
        else if (m != null && m.trim().startsWith("/")) dir = m.trim();
        return dir;
    }
    static void emuHz(String pkg) {
        if (pkg == null || !pkg.startsWith("org.ppsspp") || !sh("pidof " + pkg).trim().isEmpty()) return;
        String ini = ppssppIni(pkg), cur = sh("grep -m1 -o '^AndroidFramerateMode = [0-9]' '" + ini + "'").trim(); if (cur.isEmpty()) return;
        boolean need = !"off".equals(user.getProperty(pkg + ".fg", "off")) && num(hzPref(fgKey(pkg)), 120) > 60, ours = learn.containsKey(pkg + ".emuhz");
        String want = need ? "0" : ours ? "1" : null; if (want == null || cur.endsWith(want)) { if (!need && ours) { learn.remove(pkg + ".emuhz"); save(learn, D + "/gov_learn.prop"); } return; }
        sh("sed -i 's/^AndroidFramerateMode = [0-9]/AndroidFramerateMode = " + want + "/' '" + ini + "'");
        if (need) learn.setProperty(pkg + ".emuhz", "1"); else learn.remove(pkg + ".emuhz"); save(learn, D + "/gov_learn.prop");
        log(pkg + " PPSSPP framerate mode " + (need ? "Default (frame generation needs 120 Hz)" : "back to Request 60 Hz"));
    }
    static void restartGame(String pkg) {
        new Thread(() -> {
            String comp = sh("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER " + pkg); comp = comp.substring(comp.lastIndexOf('\n') + 1).trim();
            if (!comp.contains("/")) { log("restart: no launcher activity for " + pkg); return; }
            String[] v = visibleTop(); closeGame(pkg, pkg.equals(v[0]) ? topTaskId : -1, true);
            try { Thread.sleep(700); } catch (InterruptedException e) { return; }
            emuHz(pkg); sh("am start --display 0 -n " + comp); log("restarted " + pkg + " with " + cfgStr(pkg));
        }, "restart").start();
    }
    // OpenGL ES or Vulkan: the GPU driver's contexts for the game's process (debugfs), whichever API submitted the most work
    static String detectApi(String pkg) {
        String pid = sh("pidof " + pkg).split("\\s+")[0]; if (pid.isEmpty()) return null;
        long gl = 0, vk = 0; int type = 0;
        for (String l : sh("cd /sys/kernel/debug/kgsl/kgsl-3d0/ctx && head -q -n3 * 2>/dev/null").split("\n")) {
            if (l.startsWith("id:")) type = !l.contains("(" + pid + ")") ? 0 : l.contains("type: VK") ? 2 : l.contains("type: GL") ? 1 : 0;
            else if (type > 0 && l.startsWith("timestamps:")) { int i = l.indexOf("queued: "); long q = i < 0 ? 0 : num(l.substring(i + 8).split(" ")[0], 0); if (type == 2) vk += q; else gl += q; }
        }
        // Android's own UI (HWUI) draws with GL in every app, often more submits than the game: real Vulkan work = a Vulkan game (PPSSPP: 1.3k VK vs 967k GL)
        return vk >= 300 ? "Vulkan" : gl + vk < 1000 ? null : "OpenGL ES";
    }
    static String apiFor;
    static boolean isHome(String p) { return p == null || home.contains(p) || BLANK_PKG.equals(p); } // our black bottom screen counts as home

    // ---------------- refresh rate
    static int curHz = 0, baseHz = 120;
    // Settings provider over binder from this process: instant (the `settings` command spawns a JVM, ~0.5 s)
    // ContentResolver from this bare process fails ("Unable to find app for caller"), so: the provider itself, as `content` does
    static Object setProv, setSrc; static Method setCall, bPut, bGet; static Constructor<?> bNew;
    static synchronized String setting(String method, String k, String v) throws Exception {
        if (setCall == null) {
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            Object h = am.getClass().getMethod("getContentProviderExternal", String.class, int.class, Class.forName("android.os.IBinder"), String.class)
                .invoke(am, "settings", 0, Class.forName("android.os.Binder").getConstructor().newInstance(), "thorgov");
            Object prov = h.getClass().getField("provider").get(h);
            Class<?> as = Class.forName("android.content.AttributionSource"), bc = Class.forName("android.os.Bundle");
            Object src = as.getConstructor(int.class, String.class, String.class).newInstance(0, "root", null);
            Method call = null; for (Method m : prov.getClass().getMethods()) if (m.getName().equals("call") && m.getParameterTypes().length == 5 && m.getParameterTypes()[0] == as) call = m;
            if (call == null) throw new NoSuchMethodException("IContentProvider.call");
            bNew = bc.getConstructor(); bPut = bc.getMethod("putString", String.class, String.class); bGet = bc.getMethod("getString", String.class);
            setProv = prov; setSrc = src; setCall = call;
        }
        Object b = bNew.newInstance(); if (v != null) bPut.invoke(b, "value", v);
        Object r = setCall.invoke(setProv, setSrc, "settings", method, k, b);
        return r == null ? null : (String) bGet.invoke(r, "value");
    }
    static boolean putSys(String k, String v) {
        try { setting("PUT_system", k, v); return true; }
        catch (Throwable e) { setCall = null; sh("settings put system " + k + " " + v); return true; }
    }
    static String getGlob(String k) {
        try { String v = setting("GET_global", k, null); return v == null ? "" : v; }
        catch (Throwable e) { setCall = null; return sh("settings get global " + k).trim(); }
    }
    // AYN's system_server deadlocks (DisplayModeDirector's refresh-rate settings observer vs a window relayout holding the display
    // SyncRoot: whole UI frozen, watchdog) when the refresh-rate settings change mid window transition. Seen 2x on 2026-12-11, both
    // on a game closing/restarting, and again 2026-12-26 on a game starting: Android froze for a minute and restarted. Waiting 1.5 s was not
    // enough, so v6.1 no longer writes them for a game: the Hz lock alone sets the panel (tested with min/peak 120/120, 60/120 and 60/60: only
    // 120 under a peak of 60 needs the setting). A write is left for that case, for a panel that provably ignores the lock (6 s), and for
    // values an older version left behind; never within 3 s of a change of the app on screen. curHz is the wanted rate at once.
    static volatile int hzWant = -1; static int hzSet = -1; static long hzReqAt, hzSetAt;
    static void setHz(int hz) {
        hzLock(sPkg != null && hz > 0 ? hz : 0); // in a game the rate is locked (see hzLock); outside games and 'app' mode (the game picks): no lock
        if (hz == 0) { if (hzSet != 0) { hzWant = 0; hzReqAt = System.currentTimeMillis(); if (testing) hzWant = -1; } if (curHz <= 0) curHz = readHz(); return; } // open range: the game's app picks the rate
        if (hz == curHz && hzSet != 0) return;
        curHz = hz; hzWant = hz; hzReqAt = System.currentTimeMillis(); if (!testing) hzSetNs = System.nanoTime() + 500_000_000L; // the lock lands within half a second
        if (testing) hzWant = -1; // the self-test never writes the real refresh rate
    }
    static volatile long topAt, hzLockAt; // the app on screen changed; the lock was set or changed
    static Object sfSvc;
    static int panelNow() { // the panel's rate this moment, 0 = unknown
        try { if (sfSvc == null) sfSvc = svc("SurfaceFlinger"); long p = num(dump(sfSvc, "--latency"), 0); return p <= 0 ? 0 : 1e9 / p > 90 ? 120 : 60; } catch (Throwable t) { return 0; } }
    /** 0 = the lock does it (or nothing to do), 1 = wait, 2 = the setting has to be written. */
    static int hzPlan(int hz, boolean game, int peak, int panel, int set, long sinceReq, long sinceTop) {
        if (game) { boolean low = peak < (hz == 0 ? 120 : hz); // hz 0 = the game picks its rate: the setting must not be in its way
            if (!low && (hz == 0 || panel == hz)) return 0;
            if (!low && (panel == 0 || sinceReq < 6000)) return 1; }
        else if (hz == set) return 0;
        return sinceReq < 1500 || sinceTop < 3000 ? 1 : 2; }
    static void hzPut(String k, String v) { if (num(getSys(k).replaceAll("\\..*", ""), -1) != num(v.replaceAll("\\..*", ""), -2)) putSys(k, v); }
    static void applyHz(long ms) { // tick
        int hz = hzWant; if (hz < 0 || ms - hzReqAt < 1500 || ms - hzSetAt < 3000) return;
        String tp = vis[0]; if (sPkg == null && tp != null && !isHome(tp) && !hands.contains(tp) && gameLike(tp)) return; // a game is opening: its session (and lock) comes in a moment
        int plan = hzPlan(hz, sPkg != null, sPkg != null ? readHz() : 0, panelHz, hzSet, ms - Math.max(hzReqAt, hzLockAt), ms - topAt);
        if (plan == 1) return;
        if (plan == 2 && sPkg != null && hz > 0) { int real = panelNow(); if (real > 0) panelHz = real; if (real == hz) plan = 0; } // the last frames' rate can be old: ask the display itself before touching the setting
        hzWant = -1; if (plan == 0) return;
        if (sPkg != null) log("hz: the lock alone doesn't give " + (hz == 0 ? "the game's own rate" : hz + " Hz (panel at " + panelHz + ")") + ", writing the setting");
        if (hz == 0) { hzPut("min_refresh_rate", "60.0"); hzPut("peak_refresh_rate", "120.0"); hzSet = 0; hzSetAt = ms; return; }
        String v = hz + ".0"; int was = hzSet > 0 ? hzSet : readHz();
        if (hz < was) { hzPut("min_refresh_rate", v); hzPut("peak_refresh_rate", v); } // never leave min above peak
        else { hzPut("peak_refresh_rate", v); hzPut("min_refresh_rate", v); }
        hzSet = hz; hzSetAt = ms; hzSetNs = System.nanoTime();
    }
    static int readHz() { try { return (int) Math.round(Double.parseDouble(getSys("peak_refresh_rate"))); } catch (Exception e) { return 120; } }

    // ---------------- session (the app currently rendering)
    static String sPkg, sKey, sLayer, hzMode = "base"; // sKey = what is learned: the package, or package#game in an emulator
    static int target, settle, good, noGain, lowFpsTicks, upTicks, ticks;
    static long sStart, lastLowerAt, lastLoweredAt;
    static Dom lastLowered; static boolean lastParked, lastBig; // lastBig: a light-load jump of > 2 steps
    static boolean searching; static int defTicks;
    static final ArrayDeque<Integer> fpsHist = new ArrayDeque<>();
    static int fps, jank, temp, cpuT, gpuT, prevRaw = -1;

    static void startSession(String pkg, String layer) {
        wifiLow(true);
        if (emuAudT == null) { emuAudT = new Thread(ThorGov::emuAudioLoop, "audWatch"); emuAudT.setDaemon(true); emuAudT.start(); } // every game: sound running dry = lag (v5.6)
        if (EMU.matcher(pkg).find()) {
            if (learn.getProperty(pkg + ".emuaud") == null) { int n = 0; for (Object k : new ArrayList<>(learn.keySet())) { String ks = (String) k; if (ks.startsWith(pkg) && (ks.contains("@") || ks.contains(".jmp.") || ks.endsWith(".oku"))) { learn.remove(ks); n++; } } // clocks it learned by fps alone were too low (melonDS prime 595 MHz): start over
                learn.setProperty(pkg + ".emuaud", "1"); save(learn, D + "/gov_learn.prop"); log(pkg + ": emulator clocks relearned with its sound as the lag signal (" + n + " old values cleared)"); } }
        recBegin(pkg); fgNote(pkg); fgFinalAt = 0; sPkg = pkg; sKey = pkg.equals(vis[0]) ? keyOf(pkg) : pkg; sTitle = sKey.equals(pkg) ? null : gameTitle(pkg); sLayer = layer; sStart = System.currentTimeMillis();
        fpsHist.clear(); good = noGain = upTicks = 0; lastLowered = null; lastRaisedAt = holdUntil = raiseHold = soloUntil = 0; raised.clear(); lowAlso.clear(); hitchAt.clear(); jankStreak = 0; ddrLvl = 0; ddrUp = false; ddrBlock = 0; lightFails = 0; prevJank = 0;
        int hz = baseHz;
        if (on("gov_hz")) { hz = wantHz(); setHz(hz); } else hzMode = "base";
        autoReset(sStart);
        initCaps(sKey, hz); launchedCfg.put(pkg, cfgStr(pkg)); apiFor = null; perfMax = false;
        if (DD.equals(pkg)) { ddPrefMt = -1; ddPrefs(); log("DroidDeck: " + (ddPin ? "its GPU hold at max is kept (only the heat limit lowers it)" : "GPU tuned by the module") + ", its cores (" + (ddCpus.isEmpty() ? "all" : ddCpus) + ") never parked"); }
        if (!pkg.equals(lookPkg)) { lookEnd(); try { slStart(pkg); } catch (Throwable t) { log("screen/sound: " + t); } lookPkg = pkg; } // same game again (key change, loading dip): its look never left
        hdrOn = hdrOf(pkg); if (!fltOf(pkg).equals(fltOn)) fltSet(fltOf(pkg)); audioPreset(pkg);
        bound = num(learn.getProperty(sKey + ".bound"), 0) / 100.0; boundStr = boundName();
        String[] ok = learn.getProperty(sKey + ".oku", "").split(","), ht = learn.getProperty(sKey + ".heat", "").split(","); int[] heat = new int[doms.size()];
        for (int i = 0; i < doms.size(); i++) {
            Dom d = doms.get(i);
            d.okU = i < ok.length ? okClamp(num(ok[i], 85) / 100.0) : 0.85;
            if (ht.length == doms.size()) heat[i] = (int) Math.max(d.top / 3, Math.min(d.top, num(ht[i], d.top) + 1));
        }
        if (ht.length == doms.size()) { boolean ld = boosting() && pkg.equals(boostFor); if (ld) lbHeat = heat; else for (int i = 0; i < heat.length; i++) doms.get(i).tceil = heat[i]; // what long play learned: after loading, not during it
            log(sKey + " starts at its learned heat ceilings " + capStr() + (ld ? ", once it has loaded" : "")); }
        sessCap = fpsCapOf(pkg); target = capT(curHz > 0 ? curHz : hz); settle = 8; sessWh = 0; sessDis = 0; // pause state belongs to the pause worker (forcing paused = false here left a frozen game)
        log("session " + sKey + " hz=" + curHz + " (" + hzMode + ") caps=" + capStr() + (searching ? " searching" : " saved"));
        osd(nameOf(pkg) + ": " + curHz + " Hz" + ("default".equals(hzMode) ? " (60/120 in Game settings)" : ""));
        if (!pkg.equals(appliedPkg) || sStart - appliedAt > 120000) { appliedPkg = pkg; appliedAt = sStart; banner("Settings applied for " + nameOf(pkg), applied(pkg), 0); } // once per launch, not on every restart in the same game
        if (boosting() && pkg.equals(boostFor) && on("gov") && !sysClocks()) boostCaps(); // still loading: the session's caps wait (else one tick at them)
    }
    // start from what this app needed last time (+1 step margin), else from the top; learned only from its own frames
    static void initCaps(String pkg, int hz) {
        for (Dom d : doms) { d.floorLvl = d.failLvl = Integer.MIN_VALUE; d.floorRetry = 0; d.cap = d.top; d.park = 0; }
        searching = true; defTicks = 0; lastLowered = null; lightTicks = 0; lightAt = lightBlock = 0;
        String[] sc = learn.getProperty(pkg + "@" + hz + ".scene", "").split(";");
        for (int k = 0; k < 2; k++) {
            String[] v = k < sc.length ? sc[k].split(",") : new String[0];
            for (int i = 0; i < doms.size(); i++) { int l = v.length == doms.size() ? (int) num(v[i], Integer.MIN_VALUE) : Integer.MIN_VALUE; if (k == 0) doms.get(i).heavyLvl = l; else doms.get(i).lightLvl = l; }
        }
        if (!on("gov")) return;
        String saved = learn.getProperty(pkg + "@" + hz);
        if (saved == null) { // nothing learned for this game: not the full top on every domain (heat while it searches)
            int c = pkg.indexOf('#'); String ps = c > 0 ? learn.getProperty(pkg.substring(0, c) + "@" + hz) : null; // the app's own learned clocks (GameHub, an emulator's menu)
            // v5.6 (smarter start): this game's own clocks learned at the other refresh rate. From 120 Hz to 60 Hz they are an upper bound
            // (the search only goes down from there); from 60 Hz to 120 Hz each domain starts 2 steps higher. Beats the generic top-2 start.
            int oh = hz <= 60 ? 120 : 60, up = hz > oh ? 2 : 0; String po = pkg.contains("#fg") ? null : learn.getProperty(pkg + "@" + oh);
            boolean other = ps == null && po != null && po.split(",").length > 2 * doms.size() + 1 && !"1".equals(po.split(",")[2 * doms.size() + 1].trim()); // only a finished search
            if (other) { ps = po; log(pkg + ": no clocks learned at " + hz + " Hz yet, starting from its " + oh + " Hz ones"); }
            String[] v = ps != null ? ps.split(",") : new String[0];
            for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); d.cap = pkg.contains("#fg") ? d.top : i < v.length ? Math.min(d.top, Math.max(d.top / 2, d.idxAtLeast(num(v[i], d.f[d.top])) + (other ? up : 0))) : Math.max(0, d.top - 2); }
            markDirty(); return; }
        searching = false; // these caps held this app before: keep them, only react to real drops or long light load
        String[] v = saved.split(",");
        int nd = doms.size();
        boolean allTop = true; for (int i = 0; i < nd && i < v.length; i++) if (num(v[i], 0) < doms.get(i).f[doms.get(i).top]) allTop = false;
        if (v.length <= 2 * nd + 1 || allTop) searching = true; // old format (pre 3.4) or never lowered: not a learned floor
        else if ("1".equals(v[2 * nd + 1].trim())) searching = true; // an unfinished search: carry on from where it got to
        for (int i = 0; i < doms.size() && i < v.length; i++) { Dom d = doms.get(i); d.cap = Math.min(d.top, d.idxAtLeast(num(v[i], d.f[d.top]))); }
        for (int i = 0, n = doms.size(); i < n && n + i < v.length; i++) { Dom d = doms.get(i); d.park = d.cap == 0 ? (int) Math.max(0, Math.min(d.maxPark, num(v[n + i], 0))) : 0; } // parked cores after the 4 clocks
        for (int i = 0, n = doms.size(); i < n && 2 * n + 2 + i < v.length; i++) { Dom d = doms.get(i); d.floorLvl = Math.min(d.lvl(), (int) num(v[2 * n + 2 + i], Integer.MIN_VALUE)); d.floorRetry = System.currentTimeMillis() + 120000; } // floors after caps, parks, mask, flag; each retested 2 min in (old false floors heal)
        if (pkg.contains("#fg")) { for (Dom d : doms) { d.cap = d.top; d.park = 0; } searching = true; } // frame generation (user 2026-12-12): full clocks first, then down one step at a time to its learned floor
        markDirty();
    }
    static long savedAt;
    static volatile boolean stalled; // Android froze or died under us: what the last moments looked like is not the game (it saved full clocks as learned, 2026-12-26)
    /** The loop itself stood still (a frozen Android call): the gap in the frames is ours, not lag. */
    static boolean afterStall(long nowMs, long last) { return last > 0 && nowMs - last > 5000; }
    static void saveCaps() { // also every minute: app_process dies on SIGTERM without shutdown hooks
        if (stalled || exiting && !testing || sysClocks()) return; // exiting: the clocks were just given back, their tops aren't learned either // System clocks: caps are just the tops, nothing learned
        if (sKey != null) { // written with the caps / at session end
            learn.setProperty(sKey + ".bound", String.valueOf(Math.round(bound * 100)));
            StringBuilder o = new StringBuilder(); for (Dom d : doms) o.append(o.length() > 0 ? "," : "").append(Math.round(d.okU * 100));
            learn.setProperty(sKey + ".oku", o.toString());
            // held heat ceilings: the next session starts from them (+1) instead of full clocks, so no hot sawtooth first
            StringBuilder h = new StringBuilder(); boolean held = false;
            for (Dom d : doms) { h.append(h.length() > 0 ? "," : "").append(d.tceil); if (d.tceil < d.top) held = true; }
            if (held) learn.setProperty(sKey + ".heat", h.toString()); else if (System.currentTimeMillis() - sStart > 900000) learn.remove(sKey + ".heat"); // a short cool session proves nothing: keep what long play learned
            StringBuilder hv = new StringBuilder(), lt = new StringBuilder(); boolean known = false;
            for (Dom d : doms) { hv.append(hv.length() > 0 ? "," : "").append(d.heavyLvl); lt.append(lt.length() > 0 ? "," : "").append(d.lightLvl); if (d.heavyLvl != Integer.MIN_VALUE || d.lightLvl != Integer.MIN_VALUE) known = true; }
            if (known && curHz > 0) learn.setProperty(sKey + "@" + curHz + ".scene", hv + ";" + lt);
        }
        if (System.currentTimeMillis() - sStart > 20000 && on("gov") && !hot() && !perfMax && lbCaps == null) { // boosted (loading) caps are never learned
            StringBuilder b = new StringBuilder();
            for (Dom d : doms) b.append(b.length() > 0 ? "," : "").append(d.f[d.cap]);
            for (Dom d : doms) b.append(',').append(d.park);
            b.append(",0,").append(searching ? 1 : 0); // search progress: resumed next session
            for (Dom d : doms) b.append(',').append(d.floorLvl);
            learn.setProperty(sKey + "@" + curHz, b.toString()); save(learn, D + "/gov_learn.prop"); savedAt = System.currentTimeMillis();
        } else if (sKey != null) { save(learn, D + "/gov_learn.prop"); savedAt = System.currentTimeMillis(); } // hot: caps not saved, the rest is
    }
    // ---------------- game priority (game_prio): Android keeps visible-but-unfocused apps (Cocoon on the bottom screen, the live
    // wallpaper, Odin's apps) in "foreground" with the same CPU weight (1024) as the game, next to SurfaceFlinger/audio which must
    // stay there. In a session every other app process goes to "background" (little cores 0-2) with weight 64, the game's
    // group is marked latency sensitive; re-applied every 2 s (Android moves processes back on state changes), undone at the end.
    static final Set<String> PRIO_KEEP = new HashSet<>(Arrays.asList("dev.claude.thortuner", "com.android.systemui", "com.odin.mapping",
        "com.android.networkstack.process", "com.android.se", "com.android.phone", "com.android.bluetooth", "su"));
    static final Map<Integer, String> demoted = new HashMap<>(); static long prioAt, killAt; static int swapBase = -1;
    static final Map<Integer, Object[]> pinfo = new HashMap<>(); // pid -> {name, uid}: read once per process, not every 2 s
    static Object[] pinfo(int pid) { Object[] o = pinfo.get(pid); if (o == null) { o = new Object[]{procName(pid), procUid(pid)}; pinfo.put(pid, o); } return o; }
    static final String SWAP = "/proc/sys/vm/swappiness";
    // the vendor moves SurfaceFlinger to system-background (little cores 0-2) while a game runs: its RT frame threads then
    // share cpu0-2 with the game's own little-core thread at the clocks we lowered. In a session it goes to foreground (all cores)
    static int sfPid; static String sfFrom;
    static void sfPlace(boolean game) {
        if (game) {
            if (sfPid <= 0) sfPid = (int) num(sh("pidof surfaceflinger"), 0);
            if (sfPid <= 0) return;
            String cs = read("/proc/" + sfPid + "/cpuset"); if (cs == null) { sfPid = 0; return; }
            if (cs.equals("/system-background")) { write("/dev/cpuset/foreground/cgroup.procs", sfPid); if (sfFrom == null) { sfFrom = "system-background"; log(sPkg + " priority: SurfaceFlinger to all cores"); } }
        } else sfFrom = null; // nothing to undo: foreground is where it lives outside games (the vendor's move is game-only)
    }
    // an app process (app uid range) that isn't the game's and isn't input/network/UI plumbing
    static boolean demote(String proc, int uid, int gameUid) {
        if (uid < 10000 || uid > 19999 || uid == gameUid || proc.isEmpty()) return false;
        int c = proc.indexOf(':'); return !PRIO_KEEP.contains(c < 0 ? proc : proc.substring(0, c));
    }
    static String procName(int pid) { String c = read("/proc/" + pid + "/cmdline"); if (c == null) return ""; int z = c.indexOf(0); return (z < 0 ? c : c.substring(0, z)).trim(); }
    static int procUid(int pid) {
        try { for (String l : java.nio.file.Files.readAllLines(new File("/proc/" + pid + "/status").toPath())) if (l.startsWith("Uid:")) return (int) num(l.substring(4), -1); } catch (Exception e) { }
        return -1;
    }
    static int memTuned = -1; // applied state of mem_tune (follows the setting live)
    static String LRU = "/sys/kernel/mm/lru_gen/enabled", PCL = "/proc/sys/vm/page-cluster"; // fields: the test points them at temp files
    // the kernel's own values are read and kept in gov.state ("memtune") before the first change, and only those are written back:
    // the old "off" wrote assumed stock values (n, 1) at every start, even if mem_tune had never been on
    static void memTune() {
        int mt = on("mem_tune") ? 1 : 0; if (mt == memTuned) return; memTuned = mt;
        String saved = state.getProperty("memtune");
        if (mt == 1) {
            if (saved == null) { String lg = read(LRU), pc = read(PCL);
                if (lg == null || pc == null) { log("memory: can't read " + (lg == null ? LRU : PCL) + ", tuning left off"); return; }
                state.setProperty("memtune", lg.trim() + " " + pc.trim()); save(state, D + "/gov.state"); }
            write(LRU, "y"); write(PCL, 0); log("memory: MGLRU on, zram read-ahead off");
        } else if (saved != null) {
            String[] v = saved.split(" "); if (v.length == 2) { write(LRU, v[0]); write(PCL, v[1]); log("memory: kernel's own reclaim back (" + saved + ")"); }
            state.remove("memtune"); save(state, D + "/gov.state");
        }
    }
    // WALT input boost: every input event (touch, each gamepad report) floors cpu0 at 1228 MHz for 100 ms. A held controller never
    // stops, so in games cpu0 sat pinned at its cap and the read-back logged "cap not in force: min 1228" in every game. Off while
    // our clocks run a game (we set the floors), the kernel's own value kept in gov.state ("inboost") and written back after
    static String IBF = "/proc/sys/walt/input_boost/input_boost_freq"; static int ibOff = -1;
    static void inputBoost() {
        int w = sPkg != null && clocksOwned ? 1 : 0; if (w == ibOff) return; ibOff = w;
        String saved = state.getProperty("inboost");
        if (w == 1) {
            if (saved == null) { String v = read(IBF); if (v == null || !v.trim().matches(".*[1-9].*")) return; // no boost here: nothing to undo
                saved = v.trim(); state.setProperty("inboost", saved); save(state, D + "/gov.state"); }
            write(IBF, saved.replaceAll("\\d+", "0")); log("input boost off in game (was " + saved + ")");
        } else ibRestore();
    }
    static void ibRestore() { String saved = state.getProperty("inboost"); if (saved == null) return; write(IBF, saved); state.remove("inboost"); save(state, D + "/gov.state"); log("input boost back (" + saved + ")"); }
    // moved pids survive a daemon restart in gov.state (else Cocoon stays on the little cores until Android re-sorts it)
    static void saveDemoted() {
        StringBuilder b = new StringBuilder(); for (Map.Entry<Integer, String> e : demoted.entrySet()) b.append(b.length() > 0 ? "," : "").append(e.getKey()).append(':').append(e.getValue());
        if (b.length() > 0) state.setProperty("demoted", b.toString()); else if (state.remove("demoted") == null) return;
        save(state, D + "/gov.state");
    }
    static final String BLK_BG = "/dev/blkio/background/blkio.prio.class"; static int gamePid; static long gameRss; static double psi;
    static String grepLine(String f, String key) { try (BufferedReader b = new BufferedReader(new FileReader(f))) { for (String l; (l = b.readLine()) != null; ) if (l.startsWith(key)) return l.substring(key.length()); } catch (Exception e) { } return ""; }
    static double memPsi() { String l = read("/proc/pressure/memory"); if (l == null) return 0; int i = l.indexOf("avg10="); if (i < 0) return 0; try { return Double.parseDouble(l.substring(i + 6, l.indexOf(' ', i))); } catch (Exception e) { return 0; } }
    static long[] memInfo() { // {MemTotal, MemAvailable} in kB
        long t = 0, a = 0;
        try (BufferedReader b = new BufferedReader(new FileReader("/proc/meminfo"))) { for (int i = 0; i < 3; i++) { String l = b.readLine(); if (l == null) break; if (l.startsWith("MemTotal:")) t = num(l.substring(9), 0); else if (l.startsWith("MemAvailable:")) a = num(l.substring(13), 0); } } catch (Exception e) { }
        return new long[]{t, a};
    }
    static List<Integer> procs(String grp) {
        List<Integer> l = new ArrayList<>();
        try { for (String x : java.nio.file.Files.readAllLines(new File("/dev/cpuset/" + grp + "/cgroup.procs").toPath())) { long v = num(x, -1); if (v > 0) l.add((int) v); } } catch (Exception e) { }
        return l;
    }

    static void prio(boolean on, long ms) {
        if (!on) {
            for (Map.Entry<Integer, String> e : demoted.entrySet()) { write("/dev/cpuset/" + e.getValue() + "/cgroup.procs", e.getKey()); write("/dev/cpuctl/" + e.getValue() + "/cgroup.procs", e.getKey()); write("/dev/blkio/cgroup.procs", e.getKey()); }
            write(BLK_BG, "no-change"); gamePid = 0; gameRss = 0;
            if (!demoted.isEmpty()) log("priority back: " + demoted.size() + " app processes");
            demoted.clear(); saveDemoted(); sfPlace(false); write("/dev/cpuctl/background/cpu.shares", 1024); write("/dev/cpuctl/top-app/cpu.uclamp.latency_sensitive", 0); prioAt = 0;
            if (swapBase >= 0) { write(SWAP, swapBase); swapBase = -1; state.remove("swap"); save(state, D + "/gov.state"); } pinfo.clear(); return;
        }
        if (ms - prioAt < 2000) return; prioAt = ms;
        int gameUid = -1; Map<Integer, String> cand = new HashMap<>(); Set<Integer> live = new HashSet<>();
        for (String g : new String[]{"top-app", "foreground"}) for (int pid : procs(g)) {
            live.add(pid); Object[] o = pinfo(pid); String n = (String) o[0];
            if (n.equals(sPkg) || n.startsWith(sPkg + ":")) { gameUid = (Integer) o[1]; if (n.equals(sPkg)) gamePid = pid; } else cand.put(pid, g);
        }
        pinfo.keySet().retainAll(live); // demoted pids sit in background now: their info is no longer needed either
        if (gameUid < 0) return; // game process not found (yet): move nothing
        write("/dev/cpuctl/background/cpu.shares", 64); write("/dev/cpuctl/top-app/cpu.uclamp.latency_sensitive", 1);
        write(BLK_BG, "idle"); // disk: background-group I/O only runs when the game's reads/writes leave the disk idle
        gameRss = gamePid > 0 ? num(grepLine("/proc/" + gamePid + "/status", "VmRSS:"), 0) : 0; // kB, for the app/dashboard
        // RAM: keep the game's pages out of zram (a swapped-in page = a decompress stall mid-frame); if memory ever gets
        // tight, cached background apps go (am kill-all only kills processes Android itself considers safe to kill)
        if (swapBase < 0) { swapBase = (int) num(read(SWAP), 100); state.setProperty("swap", String.valueOf(swapBase)); save(state, D + "/gov.state"); write(SWAP, 30); }
        long[] mem = memInfo();
        psi = memPsi(); // % of the last 10 s some task stalled waiting for memory: pressure the free figure can't show
        if (mem[0] > 0 && (mem[1] < mem[0] * 0.12 || psi >= 10) && ms - killAt > 60000) { killAt = ms; sh("am kill-all"); log(sPkg + " memory pressure (" + mem[1] / 1024 + " MB free, stall " + psi + "%): cached apps closed"); }
        sfPlace(true);
        StringBuilder moved = new StringBuilder();
        for (Map.Entry<Integer, String> e : cand.entrySet()) {
            int pid = e.getKey(); Object[] o = pinfo(pid); String n = (String) o[0];
            if (!demote(n, (Integer) o[1], gameUid)) continue;
            write("/dev/cpuset/background/cgroup.procs", pid); write("/dev/cpuctl/background/cgroup.procs", pid); write("/dev/blkio/background/cgroup.procs", pid);
            if (!demoted.containsKey(pid)) { demoted.put(pid, e.getValue()); moved.append(moved.length() > 0 ? ", " : "").append(n); }
        }
        if (moved.length() > 0) { log(sPkg + " priority: to background " + moved); saveDemoted(); osd('b', "Held back " + demoted.size() + " background app" + (demoted.size() == 1 ? "" : "s") + " so " + nameOf(sPkg) + " gets the CPU"); }
    }
    // wifi_lowlatency: radio power-save off only while a game runs (forced always it cost ~80 mA = 0.3 W in menus and asleep)
    static Boolean wifiLowOn;
    static void wifiLow(boolean on) {
        boolean want = on && on("wifi_lowlatency");
        if (wifiLowOn != null && wifiLowOn == want) return; wifiLowOn = want;
        String v = want ? "enabled" : "disabled";
        new Thread(() -> sh("cmd wifi force-low-latency-mode " + v + "; cmd wifi force-hi-perf-mode " + v), "wifi").start(); log("wifi low latency " + v);
    }
    static void endSession(String why) {
        if (sPkg == null) return;
        if (sPkg.startsWith("org.ppsspp")) { String ep = sPkg; new Thread(() -> { try { Thread.sleep(4000); } catch (InterruptedException e) { } emuHz(ep); }, "emuhz").start(); }
        if (sbCaps != null) standbyRestore(); // never save standby's lowest clocks as learned caps
        if (lbCaps != null || boosting() && sPkg.equals(boostFor)) boostEnd("session end"); // nor the loading boost's full clocks (another app now loading keeps its boost)
        prio(false, 0); ddrLvl = 0; ddrUp = false;
        saveCaps(); save(learn, D + "/gov_learn.prop"); // bound/okU/heat kept even when hot caps aren't
        log("end " + sPkg + " (" + why + ") caps=" + capStr() + " " + boundStr);
        synchronized (pauseLock) { wantPause = false; } if (paused) pauseGame(false); statsEnd(); recPause();
        // the game's look (filter, HDR, sliders, speaker preset) stays until the app itself leaves (lookTick): a session restart in the
        // same game (key change, loading dip) used to drop the CRT filter for a second (user 2026-12-12)
        sPkg = sKey = sLayer = null; hzMode = "base"; panelHz = 0; hzFollow = false; appReq = 0; hzLock(0); wifiLow(false);
        for (Dom d : doms) { d.cap = d.top; d.park = 0; }
        markDirty();
    }
    static String lookPkg;
    static void lookEnd() {
        String p = lookPkg; if (p == null) return; lookPkg = null;
        try { slEnd(p); } catch (Throwable t) { log("screen/sound: " + t); }
        audioPreset(null); hdrOn = "off"; fltSet("off");
    }
    static void lookTick(String top, String bot, boolean screen) { if (lookPkg != null && sPkg == null && (!screen || !(lookPkg.equals(top) || lookPkg.equals(bot)))) lookEnd(); }
    static String capStr() { StringBuilder b = new StringBuilder(); for (Dom d : doms) b.append(d.name).append('=').append(d.mhz()).append(d.parkEff() > 0 ? "-" + d.parkEff() + "c" : "").append(' '); return b.toString().trim(); }
    // one control step while a session runs (every 250 ms; windows are the last 1 s of frames)
    static void control(long now) {
        long[] b = new long[doms.size()]; int[] pk = new int[b.length]; for (int i = 0; i < b.length; i++) { b[i] = doms.get(i).mhz(); pk[i] = doms.get(i).parkEff(); }
        control0(now);
        for (int i = 0; i < b.length; i++) if (doms.get(i).mhz() != b[i] || doms.get(i).parkEff() != pk[i]) changedAt = System.currentTimeMillis();
        for (int i = 0; i < b.length; i++) { Dom d = doms.get(i); int a = d.parkEff(); if (a > pk[i]) { osd('p', "Turned off " + a + " " + label(d) + " core" + (a > 1 ? "s" : "") + ": not needed, still " + fps + " fps"); log(sPkg + " park " + d.name + " " + a); } else if (a < pk[i]) { osd('w', "Turned " + label(d) + " cores back on: game needed more"); log(sPkg + " unpark " + d.name + " " + a); } }
        StringBuilder up = new StringBuilder(), dn = new StringBuilder();
        for (int i = 0; i < b.length; i++) { Dom d = doms.get(i); long a = d.mhz(); if (a != b[i]) (a > b[i] ? up : dn).append(up.length() + dn.length() > 0 ? ", " : "").append(label(d)).append(' ').append(b[i]).append(" \u2192 ").append(a); }
        if (up.length() > 0) osd('u', "Sped up " + up + ": game was stuttering");
        else if (dn.length() > 0) osd('d', "Slowed " + dn + ": not needed, still " + fps + " fps");
    }
    static int jankStreak; static long lastJankAt; static volatile long govQuietUntil;
    static volatile long changedAt; // last clock, core or setting change: Thor Manager's red/green dot
    static String capOsd() { StringBuilder b = new StringBuilder(); for (Dom d : doms) b.append(b.length() > 0 ? ", " : "").append(label(d).replace(" CPU", "")).append(' ').append(d.mhz()).append(d.parkEff() > 0 ? " (" + d.parkEff() + " off)" : ""); return b + " MHz"; }
    static String label(Dom d) { return d.gpu ? "GPU" : d.name.equals("cpu0") ? "little CPU" : d.name.equals("cpu3") ? "mid CPU" : "big CPU"; }
    static final Map<String, String> names = new HashMap<>();
    // what the user sees in messages: the running game's own name ("Megabonk"), never the launcher/emulator that hosts it ("DroidDeck")
    static String sTitle;
    static String nameOf(String pkg) {
        if (pkg == null) return "";
        if (pkg.equals(sPkg) && sTitle != null) return sTitle;
        if (pkg.equals(vis[0]) && topGame != null) return gameTitle(pkg);
        return appName(pkg);
    }
    static String appName(String pkg) {
        if (pkg == null) return "";
        return names.computeIfAbsent(pkg, k -> {
            try {
                Object pm = ctx.getClass().getMethod("getPackageManager").invoke(ctx);
                Object ai = pm.getClass().getMethod("getApplicationInfo", String.class, int.class).invoke(pm, k, 0);
                return String.valueOf(pm.getClass().getMethod("getApplicationLabel", Class.forName("android.content.pm.ApplicationInfo")).invoke(pm, ai));
            } catch (Throwable t) { return k.substring(k.lastIndexOf('.') + 1); }
        });
    }
    static long testMs; static long[] testFrames; // self-test: simulated clock and frames
    static volatile long stillAt; // last time the picture was still (see window)
    static boolean still(long ms) { return ms - stillAt < 1000; } // and 1 s after: the window still holds the idle gap
    static long sampledAt; // FPS/frame times are measured every tick, not only when control runs (launch boost, standby and pause skip it: the tile sat on "waiting for frames")
    static void sample(long now) {
        long[] pr = testFrames != null ? testFrames : presents(sLayer); frames = pr; lats = pr != null ? Arrays.copyOf(latTmp, latN) : null; // also Thor Manager's frame time graph
        if (testFrames == null && vsync > 0 && pr != null) panelHz = 1e9 / vsync > 90 ? 120 : 60;
        if ("app".equals(hzMode) && testFrames == null && vsync > 0) { int h = 1e9 / vsync > 90 ? 120 : 60; if (h != curHz) { curHz = h; target = capT(h); fpsHist.clear(); log(sKey + " runs the panel at " + h + " Hz (its own choice)"); } }
        int[] w = window(pr, now, target); fps = w[0]; jank = w[1]; sampledAt = now; if (w[2] == 1 && !starved()) stillAt = testMs > 0 ? testMs : System.currentTimeMillis();
    }
    // long frame gaps with a domain busy (>= 85%) = the game is too slow to draw, not a still picture (RotMG at minimum clocks:
    // cpu0/cpu3 92% at 556/614 MHz, a frame every 100-250 ms read "still" = fps at target, so clocks never rose)
    static boolean starved() { for (Dom d : doms) if (d.util >= 0.85) return true; return false; }
    static void control0(long now) {
        long ms = testMs > 0 ? testMs : System.currentTimeMillis();
        sample(now);
        for (Dom d : doms) d.work(d.util * d.f[d.effCap()], ms);
        boolean stl = still(ms); if (stl) { fps = target; jank = 0; } // still picture: nothing late, clocks drop on load alone (user: stuck at max on the Roblox menu)
        if (fps < 5 && held(sKey, sPkg) && testFrames == null) return; // menu of a held game: show it, change no clocks
        if (ms < govQuietUntil) { if (!thawing) thaw(); prevJank = 0; defTicks = 0; hitchAt.clear(); good = 0; return; } // just thawed (standby, pause): its first frames hitch, not a lag
        thawing = false;
        if (!stl) { fpsHist.addLast(fps); while (fpsHist.size() > 32) fpsHist.removeFirst(); }
        if (ms - savedAt > 60000) saveCaps();
        if (!on("gov")) { for (Dom d : doms) { d.cap = d.top; d.park = 0; } }
        if (settle > 0) { settle--; return; }

        boolean deficit = fps < target - Math.max(3, target * 0.1) || jank >= 3; // user 2026-12-08: odd stutters are fine, only a real fps drop or a stutter streak raises clocks
        // app runs faster than the target we settled on (e.g. menu 30 -> gameplay 60): follow it up
        if (!(sKey + "@" + curHz).equals(runK)) { runK = sKey + "@" + curHz; runT = 0; runN = 0; limAt = 0; }
        int sn = stl ? -1 : snap(fps, curHz); if (sn > runT) { if (++runN >= 3) { runT = sn; runN = 0; } } else runN = 0; // the highest clean tier it held 3 ticks: its own rate (60 at 120 Hz for a 60 fps game)
        if (!stl && (fps >= capT(curHz) - 3 || runT > 0 && fps >= Math.min(runT, capT(curHz)) - 3)) fullAt = ms; // the game reached its own rate: a later drop to a lower tier is us (see appLimited). capT alone never fired for a 60 fps game at 120 Hz: Banjo-Tooie went 60 -> 'app-limited' 30 in 23 s and the clocks then held it at 30-40
        if (target < runT && target < capT(curHz) && !stl && fps >= 20) { // below its own rate: back up fast when it tries, and re-check every 45 s (clocks sized for 30 hold it at 30)
            upTicks = fps > target + 2 ? upTicks + 1 : 0;
            if (upTicks >= 3 || limAt > 0 && ms - limAt > 45000) { target = Math.min(capT(curHz), runT); upTicks = 0; noGain = 0; limAt = 0; log(sKey + " target back to " + target + " (its own rate)"); } }
        else if (fps > target + 3 && target < curHz) { if (++upTicks >= 8) { target = Math.min(capT(curHz), tierAbove(fps, curHz)); upTicks = 0; noGain = 0; log(sKey + " target up " + target); osd(nameOf(sPkg) + " now runs at " + target + " fps"); } } else upTicks = 0;

        if ("auto".equals(hzMode) && on("gov_hz")) { int h = hzLook(ms, now); if (h != 0) { autoSwitch(h, ms); return; } }
        if (!on("gov")) return;
        if (sysClocks()) { perfMax = false; boolean ch = false; for (Dom d : doms) if (d.cap != d.top || d.park != 0) { d.cap = d.top; d.park = 0; ch = true; } if (ch) markDirty(); return; } // no module clock changes
        boolean mx = "max".equals(cpuMode(sPkg)) && "max".equals(gpuMode(sPkg));
        if (mx != perfMax) { perfMax = mx; if (!mx) initCaps(sKey, curHz); log(sPkg + (mx ? " clocks: max" : " clocks: lowest that hold fps")); }
        if (perfMax) { boolean ch = false; for (Dom d : doms) if (d.cap != d.top || d.park != 0) { d.cap = d.top; d.park = 0; ch = true; } if (ch) markDirty(); return; } // heat ceilings still apply
        { boolean ch = false; for (Dom d : doms) if (d.pinned() && (d.cap != d.top || d.park != 0)) { d.cap = d.top; d.park = 0; ch = true; } if (ch) markDirty(); } // CPU or GPU on Max alone: that side pinned, the other still adaptive
        Dom hottest = null; for (Dom d : doms) if (hottest == null || d.util > hottest.util) hottest = d;
        learnBound();
        Dom bn = bottleneck();
        // Clock controller (continuous): every change can hitch a frame, so one domain, one step at a time.
        //  - fps steady at target: after 6 s clean and 6 s since the last change, the least loaded domain (under 85%) that is
        //    above its floor goes one step down: the initial descent, and the slow drift back down after a raise.
        //    A busy domain (>= 85%) goes last, one step after 12 s clean: only fps shows its headroom
        //  - a lag within 8 s of a step down undoes it; the same level lagging twice is the domain's floor
        //  - floors are held; one step below a floor is retried 10 min after it was set, 2 min into a session (false floors heal)
        //  - lag otherwise (fps under target, 3 hitches in 10 s): the busiest domain one step up, every 4 s while it lasts,
        //    then 20 s held before drifting down again; a raise that didn't lift fps is undone and raising waits 20 s
        // 6 separate hitches within 20 s are a stutter even if the average frame rate holds (was 2 in 60 s: too touchy, user 2026-12-08). The controller settles just under
        // this line, so it IS the steady hitch rate: 3-in-10 s gave ~9 missed frames/min in Warframe, 2-in-15 s ~5, max clocks ~1.5
        boolean burst = false;
        if (jank > 0 && prevJank == 0) { hitchAt.addLast(ms); while (ms - hitchAt.peekFirst() > 20000) hitchAt.removeFirst(); if (hitchAt.size() >= 6) { burst = true; hitchAt.clear(); } }
        prevJank = jank;
        if (!burst && !deficit && testFrames == null && (ms - emuLagAt < 1500 && emuS() || ms - audLagAt < 2500 && !audNoHelp)) burst = true; // emulator sound running dry: behind while fps reads 60
        if (deficit && ++defTicks < (fps < target * 0.7 ? 1 : fps < target * 0.8 ? 2 : 5) && !burst) return; // a big drop (< 70%): raise on the first 250 ms tick // a big drop: raise on the first 250 ms tick (was 2); small: 1 s (was 1.25) // one hitch: wait, neither good nor bad
        if (deficit || burst) {
            defTicks = 0; good = 0;
            if (rbAt > 0 && ms - rbAt < 10000 && rbPrime != null) { // the rebalance just taken caused it: back, not again for 10 min
                rbUndo(); rbAt = 0; rbKeep = 0; rbBlock = ms + (++rbFails >= 2 ? 600000 : 180000); markDirty(); settle = 4; // one lag can be the scene: 3 min, twice 10 min
                log(sKey + " rebalance lagged: back to " + capStr()); return; }
            if (lastLowered != null && ms - lastLoweredAt < 8000) { // the step down just taken caused it: undo
                Dom d = lastLowered; if (lastParked) d.park = Math.max(0, d.park - 1); else d.cap = Math.min(d.top, lastLowFrom);
                d.okU = okClamp(d.okU - 0.03); // it can't run that loaded here
                boolean multi = !lowAlso.isEmpty() || lastBig; jumpResult(false); undo(lowAlso); // a big jump lagging says nothing about the floor either
                lastLowered = null; holdUntil = ms + 10000; markDirty(); settle = 8;
                // several lowered at once: can't tell which lagged, so no floor; one domain at a time for a minute finds it, and no 30 s light retest
                // of this domain for 2 min (bigFailAt): it looped 844 -> 499 -> lag every 30 s on Mupen, a hitch each
                if (multi) { soloUntil = ms + 60000; d.bigFailAt = ms; log(sKey + " lag after lowering several: back to " + capStr() + ", one at a time for 60 s"); }
                // one lag can be the game (online, loading); the same level lagging twice is the floor
                // every retry is another stutter: the first lag holds this level for 2 min (could be loading), a second for 10 min
                else if (fps >= target / 2) {
                    boolean again = d.failLvl == d.lvl(); d.failLvl = d.lvl();
                    d.floorLvl = d.lvl(); d.floorUtil = lastLowUtil; d.floorRetry = ms + (again ? 600000 : 120000);
                    log(sKey + " " + d.name + (again ? " floor " : " held 2 min at ") + d.mhz() + (d.parkEff() > 0 ? "-" + d.parkEff() + "c" : "") + ": " + capStr());
                }
                return;
            }
            boolean gap = false; for (Dom d : doms) if (need(d) >= 0.85 && canRaise(d) && !noHelp.contains(d) && (d.heavyLvl == Integer.MIN_VALUE || d.lvl() >= d.heavyLvl)) gap = true; // the limiter isn't one heavy clocks would raise
            if (!gap && ms >= raiseHold && toHeavy(ms)) return; // a demanding area: straight to the clocks that held it last time
            if (ms - lastRaisedAt < 3000) return; // the last raise needs a moment to show
            // lowering comes first: a raise that didn't lift fps (menu, loading, network, a core busy at any clock) is taken back
            if (!raised.isEmpty() && !jankRaise && ms - lastRaisedAt < 12000 && fps <= fpsAtRaise + 2) { // (a raise for hitches can't lift fps: judged by hitches)
                StringBuilder n = new StringBuilder(); for (Dom d : raised) { d.okU = okClamp(d.okU + 0.02); n.append(n.length() > 0 ? "+" : "").append(d.name); }
                raiseResult(false); noHelp.addAll(raised); noHelpAt = ms; // next lag tries another domain first
                undo(raised); raiseHold = ms + 6000; markDirty(); settle = 4; // short wait: the next try is a different domain
                log(sKey + " raising " + n + " didn't help (" + fpsAtRaise + " -> " + fps + " fps): back to " + capStr());
                appLimited(); return;
            }
            if (ddrUp && ms - ddrAt >= 3000 && fps < target - 1 && fps < fpsAtDdr + 5) { // didn't reach the target or lift fps clearly: back, blocked 10 min. Was +3 = RotMG's own fps noise, so it stepped up to 2736 MHz over 2 min without helping (80 C)
                ddrUp = false; ddrLvl = 0; ddrBlock = ms + 600000; markDirty(); log(sKey + " memory floor didn't help: back to scaling, not again for 10 min"); appLimited(); return;
            }
            if (ms < raiseHold) { appLimited(); return; } // clocks didn't help just now: wait 20 s before trying again
            // every saturated domain (CPU cluster and/or GPU) goes up together: raising only one leaves the other limiting fps
            boolean big = fps < target * 0.8; int extra = 0;
            if (ms - noHelpAt > 120000) noHelp.clear(); // 2 min on: everything may be tried again
            raised.clear(); for (Dom d : doms) if (need(d) >= 0.85 && canRaise(d) && !noHelp.contains(d)) raised.add(d);
            if (raised.size() == 1 && raiseUseless(raised.get(0))) { // known not to help alone in this game: the busiest other domain with real work goes up instead
                Dom o = null; for (Dom d : doms) if (d != raised.get(0) && d.util >= 0.5 && canRaise(d) && !noHelp.contains(d) && !raiseUseless(d) && (o == null || d.util > o.util)) o = d;
                if (o != null) { raised.clear(); raised.add(o); } }
            // lag with a working cluster below a parked one: the heavy thread can only speed up on the faster cluster, so wake it at its top
            // (lowering finds its clock later). RotMG under FEX: thread spread over mid (56-77%), prime parked, 42-49 fps; prime on = 60 fps
            List<Dom> woke = new ArrayList<>();
            for (Dom b : doms) if (deficit && !b.gpu && b.util >= 0.5) { // fps deficit only: a hitch at 59-60 fps woke melonDS's parked big core to 2841 MHz (its emulation thread lives on mid)
                for (Dom d : doms) if (!d.gpu && d.cpus[0] > b.cpus[0] && (d.parkEff() > 0 || d.util < 0.1 && d.f[d.effCap()] < b.f[b.effCap()] && d.effCap() < Math.min(d.top - 2, d.ceil())) && !woke.contains(d) && !noHelp.contains(d)) { woke.add(d); if (!raised.contains(d)) raised.add(d); } } // also a faster cluster capped under the busy one and left idle by the scheduler
            Dom up = raised.isEmpty() ? null : raised.get(0);
            if (up == null && bn != null && bn.util >= 0.5 && canRaise(bn) && !noHelp.contains(bn)) up = bn; // no clear busiest: the game's learned bottleneck
            if (up == null && hottest.util >= 0.6 && canRaise(hottest) && !noHelp.contains(hottest)) up = hottest;
            // the usual pick didn't lift fps: the next busiest domain, down to 25% load. A translated PC game (RotMG under Wine/DXVK)
            // waits on each GPU frame: GPU at 124 MHz showed 40% busy yet held it at 48-57; stock clocks (GPU 615) gave a solid 60
            if (up == null && deficit && !noHelp.isEmpty()) { for (Dom d : doms) if (!noHelp.contains(d) && d.util >= 0.25 && canRaise(d) && (up == null || d.util > up.util)) up = d; if (up != null) extra = 1; }
            // hitches at the target rate with nothing busy: a single heavy frame needs burst headroom the averaged load can't show;
            // only the busiest domain steps (measured on Warframe: raising every working domain pinned mid near max, same 4-7 hitches/min)
            if (up == null && burst && !deficit && hottest.util >= 0.5 && canRaise(hottest)) up = hottest; // at low load the hitch is the game/emulator, not the clock
            if (up == null && temp < tLimit - 2 && (temp < tLimit - 5 || ms - lastRaisedAt > 12000)) { // within 5 C of the limit only every 12 s: heat lags the clock, 4 s lifts overshot to 83 C. busy domain pinned by a held heat ceiling: lift it while not trimming (trim takes it back at limit-2)
                Dom pin = null;
                for (Dom d : doms) if (d.util >= 0.6 && d.park == 0 && d.cap >= d.tceil && d.tceil < d.top && (pin == null || d == bn || pin != bn && d.util > pin.util)) pin = d;
                if (pin != null) {
                    pin.tceil++; pin.cap = pin.tceil; raised.clear(); log(sKey + " lag at " + temp + "C: heat ceiling " + pin.name + " +1 " + capStr());
                    lastRaisedAt = ms; holdUntil = ms + 20000; markDirty(); settle = 8; return;
                }
            }
            if (up == null) {
                boolean maxed = false; for (Dom d : doms) if (d.util >= 0.85) maxed = true; // busy at its top/heat ceiling
                if (maxed && ddrLvl < DDR_F.length - 1 && ms >= ddrBlock && ms - ddrAt > 3000) { // memory clock is the lever left
                    ddrLvl++; ddrAt = ms; ddrUp = true; fpsAtDdr = fps; markDirty(); settle = 4;
                    log(sKey + " lag with clocks at top: memory floor " + DDR_F[ddrLvl] / 1000 + " MHz"); osd('u', "Sped up memory to " + DDR_F[ddrLvl] / 1000 + " MHz: CPU/GPU already at max"); return;
                }
                appLimited(); return; // nothing busy to raise: the game sets this rate (menu 30, its own cap)
            }
            if (raised.isEmpty()) raised.add(up);
            fpsAtRaise = fps; jankRaise = !deficit;
            // hitch raises < 12 s apart: the step wasn't enough, the next goes 2 then 3 steps (Dolphin climbed 1 step / 10 s from
            // too low, ~80 late frames in 2 min; Warframe's raises are > 20 s apart, so its single steps are unchanged)
            if (jankRaise) { jankStreak = ms - lastJankAt < 12000 ? jankStreak + 1 : 1; lastJankAt = ms; }
            extra = Math.max(extra, jankRaise ? Math.min(2, jankStreak - 1) : 0);
            if (jankRaise && emuS() && ms - emuLagAt < 1500) { extra = Math.max(extra, 1); for (Dom d : doms) if (emuHot(d) && canRaise(d) && !raised.contains(d)) raised.add(d); } // emulator behind: 2 steps, and the emulation thread's cluster with them
            for (Dom d : raised) {
                d.undoCap = d.cap; d.undoPark = d.park;
                if (woke.contains(d)) { d.park = 0; d.cap = Math.min(Math.max(0, d.top - 2), d.ceil()); } // wakes below its top 2 steps (the costliest MHz): RotMG held 60 at 2592; real lag still climbs
                else if (d.park > 0) d.park = big ? 0 : d.park - 1;
                else { // one step (two on a big drop); up to what its measurable load (< 97%) says it needs
                    int e = d.effCap(), to = e + (big ? 2 : 1) + extra;
                    if (d.util < 0.97) to = Math.max(to, Math.min(e + (big ? 3 : 2), needIdx(d)));
                    d.cap = Math.min(Math.min(d.top, d.ceil()), to);
                    if (jankRaise && d.top > 4) d.cap = Math.min(d.cap, Math.max(d.undoCap, d.top - 2)); /* also when already at top-2: a 2nd hitch put the prime 2841 -> 3187 for 2 min at 60 fps (RotMG 76 C, 7.8 W) */ // hitches with fps held: never into the top 2 steps (costliest MHz; RotMG 'hitches at 59' put the prime at 2726-3187), real fps drops still go there
                }
                d.okU = okClamp(d.okU - 0.02); // lag at this load: keep more headroom
            }
            if (jankRaise) for (Dom d : raised) { if (d.lvl() > d.floorLvl) { d.floorLvl = d.lvl(); d.floorUtil = d.util; } d.floorRetry = Math.max(d.floorRetry, ms + 120000); } // hitches at the level below: hold this one 2 min
            if (jankRaise) log(sKey + " hitches at " + fps + " fps: raised " + capStr() + ", held 2 min");
            lastRaisedAt = ms; holdUntil = ms + 10000; markDirty(); settle = 4;
            return;
        }
        defTicks = 0; noGain = 0; // fps held: the last raise stays, and is what this demanding area needs
        ddrUp = false; if (ddrLvl > 0 && ms - ddrAt > 20000 && ms - lastRaisedAt > 20000) { ddrLvl--; ddrAt = ms; markDirty(); } // memory floor drifts back down 1 step / 20 s clean
        if (!raised.isEmpty() && fps > fpsAtRaise + 2) raiseResult(true);
        for (Dom d : raised) d.heavyLvl = Math.max(d.heavyLvl, d.lvl()); raised.clear();
        if (lastLowered != null && ms - lastLoweredAt > 8000) { // held: that step stays, remembered for this kind of scene
            jumpResult(true); boolean lt = lightScene(); lowAlso.add(lastLowered);
            for (Dom d : lowAlso) if (lt) d.lightLvl = d.lvl(); else d.heavyLvl = d.lvl();
            for (Dom d : lowAlso) if (d.lvl() < d.floorLvl) d.floorLvl = d.lvl(); // a step under the floor held: the floor follows (else hitch-raise floors near the top stuck and only slow retests came back down)
            lastLowered = null; lowAlso.clear();
        }
        good = jank > 0 ? 0 : good + 1; // a missed frame: no step down right after it
        if (lightAt > 0 && ms - lightAt > 60000) lightFails = 0; // light clocks held a minute: they fit
        if (!sKey.contains("#fg") && !emuS() && lightScene() && fitsLight()) { // a light area: straight down to the clocks that held light areas before
            if (++lightTicks >= 8 && ms >= holdUntil && ms >= lightBlock) {
                for (Dom d : doms) if (d.lightLvl != Integer.MIN_VALUE && d.lvl() > Math.max(d.lightLvl, d.thrIdx(ms)) && !(d == rbMid && ms < rbKeep)) setLvl(d, Math.max(d.lightLvl, d.thrIdx(ms)));
                lightTicks = 0; lightAt = ms; lastLowered = null; good = 0; settle = 4; markDirty();
                log(sKey + " light area: light clocks " + capStr()); return;
            }
        } else lightTicks = 0;
        if (rebalance(ms)) return;
        Dom pick = null, probe = null, busy = null; boolean unknown = false;
        for (Dom d : doms) {
            boolean canLower = !d.pinned() && (d.cap > 0 || on("core_park") && !noPark() && d.park < d.maxPark);
            if (!canLower || d == rbMid && ms < rbKeep && d.lvl() <= rbMidLvl) continue; // only the level the rebalance set: a later demanding-area jump raised floorLvl (RotMG mid held at 2592, 20% load, 10 min)
            if (d.floorLvl == Integer.MIN_VALUE) unknown = true;
            // a busy domain with fps held: its load doesn't show headroom (engines spin a core at 100% at any clock), only fps does
            if (emuS() && (d.util >= 0.85 || emuHot(d))) continue; // an emulator thread at full load (or its emulation thread >= 75%) needs that clock (its fps won't show it)
            if (d.util >= 0.85) { if ((d.lvl() > d.floorLvl || ms > d.floorRetry) && (busy == null || d.lvl() > busy.lvl())) busy = d; continue; }
            if (d.lvl() > d.floorLvl) { if (pick == null || d.util < pick.util) pick = d; }
            else if ((ms > d.floorRetry || d.util < d.floorUtil * 0.6 && ms - d.probeAt > 60000 || d.util < 0.4 && d.failLvl != d.lvl() && ms - d.probeAt > 30000 && ms - d.bigFailAt > 120000) && (probe == null || d.util < probe.util)) probe = d; // lighter-scene probes at most 1/min // 10 min on it, or a much lighter scene than where it was found
        }
        if (searching && !unknown) { searching = false; saveCaps(); log(sKey + " lowest clocks found " + capStr()); osd("Lowest clocks for " + nameOf(sPkg) + ": " + capOsd() + " at " + fps + " fps"); }
        if (unknown) searching = true;
        if (pick == null) pick = probe;
        if (pick == null && busy != null) { pick = busy; if (busy.lvl() <= busy.floorLvl) probe = busy; } // last: one step, after 12 s clean
        boolean light = pick != null && pick.util < 0.4, fgS = sKey != null && sKey.contains("#fg") || emuS(); // nearly idle domain (light scene): step every 1.5 s instead of 3
        if (fgS) light = false; // frame generation: low CPU load is the GPU doing the extra frames, not headroom; emulators: a quiet menu or pause isn't headroom for the game behind it
        boolean idle = pick != null && pick.util < 0.1; // (user 2026-12-12: "lowering very slowly, make it more efficient"): steps every 2 s clean; FG/emulators every 4 s, their idle clusters every 2 s
        if (snapDown(ms)) return;
        if (pick == null || ms < holdUntil || good < (fgS ? (idle ? 8 : 16) : light ? 4 : pick == busy ? 32 : 8) || ms - lastLowerAt < (fgS ? (idle ? 2000 : 4000) : light ? 1000 : 2000)) return;
        if (pick == probe) { pick.probeAt = ms; boolean lighter = ms <= pick.floorRetry; pick.floorRetry = ms + 600000; log(sKey + (lighter ? " lighter scene (" + Math.round(pick.util * 100) + "% vs " + Math.round(pick.floorUtil * 100) + "%)" : " retesting its floor") + ": trying " + pick.name + " one step lower"); }
        for (Dom d : doms) if (d.util > d.okU && d.util < 0.98) d.okU = okClamp(d.okU + (d.util - d.okU) * 0.2); // 6 s clean at this load: it's fine
        lastBig = false; jumped.clear(); lastParked = pick.effCap() == 0; lastLowUtil = pick.util; lastLowFrom = pick.effCap();
        if (lastParked) { pick.cap = 0; pick.park++; }
        else { // from the heat ceiling if lower; 2 steps when its load says so, never past its floor (a probe goes 1)
            int e = pick.effCap(), to = Math.min(e - 1, Math.max(e - 2, needIdx(pick)));
            if (pick != probe && ms >= soloUntil && ms >= lightBlock && pick.util < 0.4 && ms - pick.bigFailAt > 120000 && jumpOk(pick)) to = Math.min(e - 1, jumpIdx(pick)); // light load: straight to 70% load (85% in one jump lagged)
            if (pick != probe && pick.floorLvl != Integer.MIN_VALUE) to = Math.max(to, pick.floorLvl);
            if (pick == probe) to = pick.util < 0.4 && (pick.failLvl != pick.lvl() || pick.util < pick.floorUtil * 0.6) && ms >= soloUntil ? // failLvl was a heavier scene (demanding-area jump): this one is much lighter (RotMG realm: cpu0 1 step/10 min at 35%)
                 Math.min(e - 1, jumpIdx(pick)) : e - 1; // light and no real lag set this floor (old hitch raises, saved caps): straight to 70% load, every 30 s
            if (fgS) to = Math.min(e - 1, Math.max(Math.min(e - 3, pick.ranIdx()), needIdx(pick, 0.75))); // (user 2026-12-13) its real clocks sat lower: straight to them, not 3 steps at a time // FG / emulators: up to 3 steps, never past 75% load (fps can't show their headroom, load can)
            to = Math.max(to, pick.thrIdx(ms)); // never under what the emulation thread needs
            if (to >= e) return; // its floor is at the heat ceiling already
            pick.cap = to; lastBig = e - to > 2; if (lastBig) jumped.add(pick);
        }
        // every other domain whose load says it has headroom (not busy, above its floor) goes down with it, up to 2 steps
        lowAlso.clear();
        if (pick != probe && pick != busy && ms >= soloUntil) for (Dom d : doms) {
            if (d == pick || d.util >= 0.85 || d.lvl() <= d.floorLvl || d.effCap() == 0 || fgS && (d.util >= 0.6 || emuS() && emuHot(d))) continue; // FG / emulators: only clusters with clear headroom come along
            int e = d.effCap(), to = Math.min(e - 1, d.util < 0.4 && ms >= lightBlock && jumpOk(d) ? jumpIdx(d) : Math.max(e - 2, needIdx(d)));
            if (d.floorLvl != Integer.MIN_VALUE) to = Math.max(to, d.floorLvl);
            to = Math.max(to, d.thrIdx(ms));
            if (needIdx(d) >= e || to >= e) continue;
            d.undoCap = d.cap; d.undoPark = d.park; if (e - to > 2) jumped.add(d); d.cap = to; lowAlso.add(d);
        }
        if (lastBig) log(sKey + " light load (" + pick.name + " " + Math.round(pick.util * 100) + "%): straight down " + capStr());
        lastLowered = pick; lastLoweredAt = lastLowerAt = ms; good = 0; settle = 4; markDirty();
    }
    static long lastRaisedAt, holdUntil, raiseHold, soloUntil; static int prevJank, lastLowFrom, fpsAtRaise; static double lastLowUtil;
    static boolean jankRaise; // the last raise answered hitches, not low fps
    static final List<Dom> raised = new ArrayList<>(), lowAlso = new ArrayList<>(); // domains raised together / lowered with lastLowered
    // (user 2026-12-12): a domain that has run far under its cap for 10-20 s with fps held doesn't need stepping down 1 at a time:
    // cap it 1 step over the highest clock it really used (any cluster the emulation thread visits shows up in that peak)
    // (user 2026-12-13): back from standby/pause = carry on from the restored clocks: a step or raise on trial before it isn't judged by
    // the wake hitches (undo/stutter memory) or counted as held through the freeze, and standby's lowest clocks aren't "what it ran at"
    static boolean thawing;
    static void thaw() { thawing = true; lastLowered = null; lowAlso.clear(); jumped.clear(); raised.clear(); noGain = 0; for (Dom d : doms) { d.obsF = d.obsPrev = 0; d.obsAt = 0; } }
    static boolean snapDown(long ms) {
        if (ms < holdUntil || ms - lastRaisedAt < 20000 || good < 20 || ms - lastLowerAt < 2000) return false; // (user 2026-12-13: clocks sat low, caps stepped down 1 by 1): 10-20 s of real clocks + 5 s clean is enough; a lag undoes it
        Dom best = null; int bestTo = 0;
        for (Dom d : doms) {
            if (d.pinned() || d.obsPrev <= 0 || d.obsPrev > d.f[d.top] * 2) continue; // one full window first
            int to = d.ranIdx(), e = d.effCap();
            if (d.floorLvl != Integer.MIN_VALUE) to = Math.max(to, d.floorLvl);
            to = Math.max(to, d.thrIdx(ms));
            if (e - to >= 2 && (best == null || e - to > best.effCap() - bestTo)) { best = d; bestTo = to; }
        }
        if (best == null) return false;
        long was = best.mhz(), ran = Math.round(best.ran() / (best.gpu ? 1e6 : 1e3)); lastParked = false; lastLowFrom = best.effCap(); lastLowUtil = best.util; lastBig = true; jumped.clear(); jumped.add(best); lowAlso.clear();
        best.cap = bestTo; best.obsPrev = 0; best.obsAt = 0;
        lastLowered = best; lastLoweredAt = lastLowerAt = ms; good = 0; settle = 4; markDirty();
        log(sKey + " " + best.name + " ran at most " + ran + " MHz with fps held: cap " + was + " -> " + best.mhz() + " " + capStr());
        return true;
    }
    static void undo(List<Dom> l) { for (Dom d : l) { d.cap = d.undoCap; d.park = d.undoPark; } l.clear(); }
    // n control ticks (250 ms each) with the game drawing fps frames/s, evenly spaced
    static void simTicks(int n, int fps) {
        for (int i = 0; i < n; i++) {
            testMs += 250; long ns = testMs * 1000000L, f[] = new long[fps];
            for (int k = 0; k < fps; k++) f[k] = ns - 1000000000L + (k + 1) * (1000000000L / fps);
            testFrames = f; control0(ns);
        }
    }
    // the raise/lower rules on simulated frames: lower first (busy domains too), undo raises that don't help, floors need 2 lags
    static void ctlTest() {
        Map<String, String> c0 = new HashMap<>(cfg); cfg.put("gov", "1"); cfg.put("core_park", "0");
        String sp = sPkg, sk = sKey; sPkg = sKey = "ctl.test"; target = curHz = 120; temp = 50; tLimit = 80; searching = false; perfMax = false;
        savedAt = Long.MAX_VALUE / 4; testMs = 1000000; settle = good = defTicks = noGain = prevJank = 0; hitchAt.clear();
        lastLowered = null; raised.clear(); lowAlso.clear(); holdUntil = raiseHold = lastRaisedAt = lastLowerAt = soloUntil = 0;
        for (Dom d : doms) { d.tceil = d.top; d.park = 0; d.cap = d.floorLvl = 2; d.failLvl = Integer.MIN_VALUE; d.floorRetry = Long.MAX_VALUE; d.util = 0.5; d.okU = 0.85; d.floorUtil = 0; d.heavyLvl = d.lightLvl = Integer.MIN_VALUE; }
        lightBlock = lightAt = 0; lightTicks = 0;
        Dom mid = doms.get(1); mid.cap = mid.top; mid.util = 1.0; // busy at any clock (COD's mid core)
        simTicks(60, 120); if (mid.cap != mid.top - 1) throw new AssertionError("busy domain lowered: " + mid.cap);
        simTicks(6, 120); // the step held 8 s: kept
        simTicks(6, 100); if (mid.cap != mid.top) throw new AssertionError("raise on lag: " + mid.cap);
        simTicks(30, 100); if (mid.cap != mid.top - 1) throw new AssertionError("useless raise undone: " + mid.cap);
        simTicks(40, 100); if (mid.cap > mid.top - 1) throw new AssertionError("no raise while held: " + mid.cap); // (100 of 120 held: app-limited may lower it)
        noHelp.clear(); noHelpAt = 0; noGain = 0; mid.cap = mid.top - 1; mid.floorLvl = 2; mid.failLvl = Integer.MIN_VALUE; mid.floorRetry = Long.MAX_VALUE; lastLowered = null; lowAlso.clear(); holdUntil = soloUntil = 0; settle = good = defTicks = 0; raiseHold = lastRaisedAt = 0; raised.clear(); simTicks(6, 100); simTicks(30, 120); if (mid.cap != mid.top) throw new AssertionError("helpful raise kept: " + mid.cap);
        mid.util = 0.5; mid.cap = mid.floorLvl = 2; Dom g = gpuDom; g.cap = g.top; g.floorLvl = Integer.MIN_VALUE; holdUntil = 0; lastLowered = null;
        for (int lag = 1; lag <= 2; lag++) {
            for (int i = 0; g.cap == g.top && i < 400; i++) simTicks(1, 120);
            if (g.cap == g.top) throw new AssertionError("gpu never lowered");
            simTicks(10, 100); // lag right after the step (4 settle ticks + 5 to count it): undone
            long hold = g.floorRetry - testMs;
            if (g.cap != g.top || g.floorLvl != g.top || (lag == 1 ? hold > 120000 : hold < 500000)) throw new AssertionError("floor after lag " + lag + ": cap " + g.cap + " floor " + g.floorLvl + " hold " + hold);
            g.floorRetry = 0; // retest now (normally 2 min later)
        }
        // CPU and GPU both saturated: raised together; both light: lowered together, a lag undoes both and goes one at a time
        for (Dom d : doms) { d.cap = d.floorLvl = 2; d.util = 0.5; d.heavyLvl = d.lightLvl = d.failLvl = Integer.MIN_VALUE; }
        mid.cap = g.cap = 3; mid.util = g.util = 1.0; holdUntil = raiseHold = lastRaisedAt = 0; raised.clear(); lastLowered = null; settle = good = defTicks = 0;
        simTicks(3, 80); if (mid.cap < 4 || g.cap < 4) throw new AssertionError("both raised: " + mid.cap + " " + g.cap);
        mid.cap = mid.top; g.cap = g.top; mid.floorLvl = g.floorLvl = Integer.MIN_VALUE; mid.util = g.util = 0.45; holdUntil = 0; raised.clear(); settle = good = defTicks = 0;
        simTicks(12, 120); if (mid.cap >= mid.top || g.cap >= g.top) throw new AssertionError("both lowered: " + mid.cap + " " + g.cap);
        simTicks(10, 90); if (mid.cap != mid.top || g.cap != g.top || soloUntil <= testMs || g.floorLvl != Integer.MIN_VALUE) throw new AssertionError("both undone: " + mid.cap + " " + g.cap);
        // lag, mid at its top 70% busy, prime parked: the prime wakes 2 steps below its top (RotMG)
        Dom pr = doms.get(2); for (Dom d : doms) { d.cap = d.floorLvl = 2; d.util = 0.5; } cfg.put("core_park", "1");
        mid.cap = mid.top; mid.util = 0.7; pr.cap = 0; pr.park = 1; pr.util = 0; soloUntil = holdUntil = raiseHold = lastRaisedAt = 0; raised.clear(); lastLowered = null; settle = good = defTicks = 0;
        simTicks(3, 80); if (pr.park != 0 || pr.cap != pr.top - 2) throw new AssertionError("prime woken: park " + pr.park + " cap " + pr.cap);
        // prime busy at its top, mid parked, fps held: rebalance moves work to mid (prime -3, mid ~1.8 GHz)
        pr.cap = pr.top; pr.park = 0; pr.util = 0.9; pr.tceil = pr.top; mid.park = 1; mid.cap = 0; mid.util = 0.1; mid.tceil = mid.top; rbBlock = rbTry = 0; rbFails = 0; holdUntil = 0; good = 12; lastLowered = null; lastLoweredAt = 0;
        if (!rebalance(10000000L) || pr.cap != pr.top - 3 || mid.park != 0 || mid.f[mid.cap] < 1785600) throw new AssertionError("rebalance: prime " + pr.cap + " mid " + mid.cap + "/" + mid.park);
        if (holdUntil <= 10000000L || rbKeep <= 10000000L) throw new AssertionError("rebalance: no trial hold");
        { // after the rebalance a demanding-area jump raised mid to its top (floorLvl, failLvl there); realm much lighter (20%): mid must come down
          rbAt = 0; rbKeep = testMs + 600000; for (Dom d : doms) { d.util = 0.9; d.floorLvl = d.lvl(); d.floorRetry = Long.MAX_VALUE; d.floorUtil = 0.9; d.probeAt = Long.MAX_VALUE / 4; d.lightLvl = Integer.MIN_VALUE; }
          mid.cap = mid.floorLvl = mid.failLvl = mid.top; mid.util = 0.2; mid.floorUtil = 1.0; mid.probeAt = 0;
          holdUntil = raiseHold = lastRaisedAt = lastLowerAt = soloUntil = lightBlock = 0; lastLowered = null; raised.clear(); settle = good = defTicks = 0;
          simTicks(24, 120); if (mid.cap > mid.top - 3) throw new AssertionError("lighter scene under a rebalance: mid " + mid.cap + "/" + mid.top); }
        { // GPU 80% busy at 2/3 of the target: it is the limiter (needs 120%), raised even though under 85% raw; CPU-bound learned, CPU heavy level set
          for (Dom d : doms) { d.cap = d.floorLvl = 3; d.park = 0; d.util = 0.3; d.heavyLvl = d.gpu ? Integer.MIN_VALUE : 5; d.tceil = d.top; d.failLvl = Integer.MIN_VALUE; d.floorRetry = Long.MAX_VALUE; }
          Dom gd = gpuDom; gd.util = 0.8; double b0 = bound; bound = -0.9; noHelp.clear(); raised.clear(); lastLowered = null; holdUntil = raiseHold = lastRaisedAt = soloUntil = 0; settle = good = defTicks = noGain = 0; rbBlock = Long.MAX_VALUE;
          simTicks(8, 80); bound = b0; rbBlock = 0;
          if (gd.cap <= 3) throw new AssertionError("GPU limiter at 80% x 120/80 not raised: " + gd.cap + " " + capStr()); }
        for (double tw : new double[]{7.9, 7.0}) { // judged by power: 8.0 W before; 7.9 W during = no saving (undone, blocked), 7.0 W = kept
            pr.cap = pr.top; pr.park = 0; pr.util = 0.9; mid.park = 1; mid.cap = 0; mid.util = 0.1; mid.floorLvl = Integer.MIN_VALUE; rbAt = 0; rbKeep = 0; rbPrime = null;
            long t0 = 20000000L; testPw = 8.0; rbBase = -1; rbBaseN = 0; rbBlock = Long.MAX_VALUE; for (int i = 0; i < 30; i++) rebalance(t0 + i * 250);
            rbBlock = rbTry = 0; rbFails = 0; holdUntil = 0; good = 12; lastLowered = null; lastLoweredAt = 0; t0 += 30 * 250;
            if (!rebalance(t0)) throw new AssertionError("rebalance (power) not taken");
            testPw = tw; for (int i = 1; i <= 44; i++) rebalance(t0 + i * 250);
            boolean back = pr.cap == pr.top && mid.park == 1 && mid.floorLvl == Integer.MIN_VALUE && rbBlock > t0;
            if (tw > 7.5 != back) throw new AssertionError("rebalance at " + tw + " W vs 8.0: prime " + pr.cap + "/" + pr.top + " mid park " + mid.park + " floor " + mid.floorLvl);
        }
        testPw = -2;
        rbAt = 0; rbPrime = null; rbMid = null; rbTry = 0; rbKeep = 0; holdUntil = 0;
        { String k0 = sKey; sKey = "x.jtest"; jumped.clear(); jumped.add(gpuDom); jumpResult(false); jumped.add(gpuDom); jumpResult(false); // 2 lags: no more jumps
          if (jumpOk(gpuDom)) throw new AssertionError("jump: still allowed after 2 lags " + learn.getProperty("x.jtest.jmp.gpu"));
          for (int i = 0; i < 3; i++) { jumped.add(gpuDom); jumpResult(true); } if (jumpOk(gpuDom)) throw new AssertionError("jump: 2 lags in 5 allowed"); jumped.add(gpuDom); jumpResult(true); if (!jumpOk(gpuDom)) throw new AssertionError("jump: holds don't re-allow");
          learn.remove("x.jtest.jmp.gpu"); sKey = k0; }
        { // launch boost: CPU caps to the top while loading, back to the session's caps when loaded, never learned
          int[] bc0 = new int[doms.size()]; for (int i = 0; i < bc0.length; i++) { bc0[i] = doms.get(i).cap; doms.get(i).cap = 2; }
          boostUntil = 1; boostAt = 0; boostFor = sPkg; boostCaps();
          for (Dom d : doms) if (d.cap != d.top || d.effCap() != Math.min(d.top, d.tceil)) throw new AssertionError("boost: " + d.name + " " + d.cap);
          boostEnd("test"); for (Dom d : doms) if (d.cap != 2) throw new AssertionError("boost end: " + d.name + " " + d.cap);
          if (lbCaps != null || boosting()) throw new AssertionError("boost end: still boosting");
          { int t0 = temp, f0 = fps, tg0 = target, tl0 = tLimit; double bg0 = ldBudget; long q0 = govQuietUntil, tm0 = testMs; tLimit = 85; // heat: eased, not ended; clocks come back when cool; ceilings lowered meanwhile too
            testMs = 5000000; boostStart(testMs, sPkg, true, false, 90000); lbLow = false; boostCaps(); if (!lbPin()) throw new AssertionError("boost: minimums not held when cool"); boostHeat(testMs + HOLD_MS, tLimit); if (lbPin() || doms.get(0).effCap() != doms.get(0).top) throw new AssertionError("boost: minimums held too long"); lbHold = true;
            temp = 80; for (int i = 0; i < 12; i++) boostHeat(testMs + i * 1000L, 85);
            for (Dom d : doms) if (lbCut != CUTS || lbPin() || d.effCap() < d.top * 0.4 || d.effCap() > d.top * 0.6) throw new AssertionError("boost heat: cut " + lbCut + " " + d.name + " " + d.effCap() + "/" + d.top);
            temp = 77; boostHeat(testMs + 20000, 85); if (lbCut != CUTS) throw new AssertionError("boost heat: given back too early");
            temp = 70; for (int i = 0; i < 20; i++) boostHeat(testMs + 30000 + i * 1000L, 85); if (lbCut != 0 || doms.get(1).effCap() != doms.get(1).top) throw new AssertionError("boost heat: not given back " + lbCut);
            doms.get(1).tceil = 3; boostEnd("test"); if (doms.get(1).tceil != doms.get(1).top || doms.get(1).cap != 2) throw new AssertionError("boost end: heat ceiling kept");
            boostStart(testMs, sPkg, true, false, 90000); boostCaps(); lbHeat = new int[doms.size()]; Arrays.fill(lbHeat, 4); if (doms.get(1).effCap() != doms.get(1).top) throw new AssertionError("learned heat ceiling during loading"); boostEnd("test");
            for (Dom d : doms) { if (d.tceil != Math.min(4, d.top) || lbHeat != null) throw new AssertionError("learned heat ceiling lost after loading"); d.tceil = d.top; }
            if (steadyMs(30, 60, 60) != 20000 || steadyMs(60, 60, 60) != 3000 || steadyMs(30, 30, 60) != 3000 || steadyMs(30, 0, 60) != 8000 || steadyMs(58, 0, 60) != 3000 || steadyMs(58, 120, 60) != 3000 || steadyMs(0, 0, 60) != 8000) throw new AssertionError("steady time");
            // loading in a game: storage + slow picture = boost, caps and floors from before the hitch come back; streaming at full fps isn't loading
            target = 60; ldFor = sPkg; ldSnap = null; ldBudget = 90; ldCpuN = 0; ldEndAt = ldCpuEndAt = ldCpuBlock = 0; long t = testMs = 6000000; temp = 60;
            fps = 60; loadLook(t, 85, 150, 0.5, false); if (boosting()) throw new AssertionError("loading: streaming at 60 fps boosted");
            Dom m = doms.get(1); m.cap = 5; m.floorLvl = 6; fps = 12; loadLook(t + 1000, 85, 60, 0.5, false);
            if (!boosting() || !boostIn || m.cap != 2) throw new AssertionError("loading: not seen, or hitch clocks kept " + m.cap); boostCaps(); testMs = t + 4000; boostEnd("test");
            if (m.cap != 2 || m.floorLvl == 6 || ldBudget > 88 || govQuietUntil < testMs) throw new AssertionError("loading end: " + m.cap + " floor " + m.floorLvl + " budget " + ldBudget);
            loadLook(t + 6000, 85, 60, 0.5, true); if (boosting()) throw new AssertionError("loading: again within 5 s");
            loadLook(t + 10000, 85, 0, 0.95, false); if (boosting()) throw new AssertionError("loading: one busy second is enough"); // CPU kind: 2 s in a row
            loadLook(t + 11000, 85, 0, 0.95, false); if (!boosting() || !ldByCpu) throw new AssertionError("loading: unpacking not seen"); testMs = t + 13000; boostEnd("test");
            loadLook(t + 20000, 85, 0, 0.95, false); loadLook(t + 21000, 85, 0, 0.95, false); if (boosting() || ldCpuBlock < t + 300000) throw new AssertionError("loading: slow scene boosted again");
            loadLook(t + 22000, 85, 60, 0.95, false); if (!boosting()) throw new AssertionError("loading: storage kind blocked too"); testMs = t + 23000; boostEnd("test");
            ldBudget = 3; loadLook(t + 40000, 85, 60, 0.5, false); if (boosting()) throw new AssertionError("loading: over budget");
            if (!sysDialog("android") || !sysDialog("com.google.android.permissioncontroller") || sysDialog("com.android.settings") || sysDialog(null)) throw new AssertionError("system dialogs");
            temp = t0; fps = f0; target = tg0; tLimit = tl0; testMs = tm0; ldBudget = bg0; govQuietUntil = q0; ldFor = null; ldSnap = null; ldEndAt = ldCpuEndAt = ldCpuBlock = 0; System.out.println("smart loading ok");
            // refresh rate: no setting is written for a game unless the lock can't do it (writing it can deadlock Android)
            if (hzPlan(60, true, 120, 60, 120, 9000, 9000) != 0 || hzPlan(120, true, 120, 120, 120, 9000, 9000) != 0 || hzPlan(0, true, 120, 60, 120, 9000, 9000) != 0 || hzPlan(60, true, 120, 0, 120, 99000, 99000) != 1 || hzPlan(60, true, 120, 120, 120, 3000, 9000) != 1
                || hzPlan(60, true, 120, 120, 120, 7000, 9000) != 2 || hzPlan(120, true, 60, 60, 60, 2000, 1000) != 1 || hzPlan(120, true, 60, 60, 60, 2000, 4000) != 2 || hzPlan(120, false, 0, 0, 120, 9000, 9000) != 0 || hzPlan(120, false, 0, 0, 60, 9000, 1000) != 1 || hzPlan(120, false, 0, 0, 60, 9000, 9000) != 2) throw new AssertionError("hz plan");
            System.out.println("hz without settings ok");
            { String k = sKey + "@" + curHz, was = learn.getProperty(k), wb = learn.getProperty(sKey + ".bound"); learn.setProperty(k, "keep"); learn.setProperty(sKey + ".bound", "keep"); stalled = true; saveCaps(); stalled = false;
              if (!"keep".equals(learn.getProperty(k)) || !"keep".equals(learn.getProperty(sKey + ".bound"))) throw new AssertionError("learned from a stall"); if (was == null) learn.remove(k); else learn.setProperty(k, was); if (wb == null) learn.remove(sKey + ".bound"); else learn.setProperty(sKey + ".bound", wb);
              if (afterStall(100000, 0) || afterStall(100000, 99000) || !afterStall(100000, 90000)) throw new AssertionError("stall"); System.out.println("stall ok"); Deck.selfTest(); topTest(); } }
          for (int i = 0; i < bc0.length; i++) doms.get(i).cap = bc0[i]; boostFor = null; lastTopApp = null;
          if (pagedIn("1234") != 2468 || pagedIn(null) != -1 || new File("/proc/vmstat").exists() && pagedIn(grepLine("/proc/vmstat", "pgpgin ")) <= 0) throw new AssertionError("paged in"); }
        cfg.put("core_park", "0"); pr.park = 0; raised.clear();
        // light load: a 20% loaded GPU drops more than 2 steps in one go; a lag right after undoes it without a floor
        for (Dom d : doms) { d.cap = d.floorLvl = 2; d.util = 0.5; }
        g.cap = g.top; g.floorLvl = Integer.MIN_VALUE; g.util = 0.2; soloUntil = holdUntil = 0; lastLowered = null; settle = good = defTicks = 0;
        simTicks(8, 120); if (g.cap > g.top - 3) throw new AssertionError("light jump: " + g.cap);
        { // a spiky load: quiet samples with a heavy one every 2 s. The jump may only go where the heavy one still fits
          Dom[] all = doms.toArray(new Dom[0]); g.cap = g.top; g.floorLvl = Integer.MIN_VALUE; soloUntil = holdUntil = 0; lastLowered = null; settle = good = defTicks = 0; int low = g.top; double heavy = 0.6 * g.f[g.top];
          for (Dom d : all) d.wkF = d.wkPrev = 0;
          for (int i = 0; i < 24; i++) { g.util = Math.min(1, (i % 8 == 0 ? heavy : 0.15 * g.f[g.top]) / g.f[g.effCap()]); simTicks(1, 120); if (low == g.top) low = g.effCap(); } // where the first step down landed
          if (g.f[low] * 0.86 < heavy) throw new AssertionError("spiky load: jumped to " + g.f[low] + " under " + heavy); if (low == g.top) throw new AssertionError("spiky load: never lowered");
          for (Dom d : all) d.wkF = d.wkPrev = 0; g.util = 0.2; g.cap = g.top; g.floorLvl = Integer.MIN_VALUE; soloUntil = holdUntil = 0; lastLowered = null; lowAlso.clear(); jumped.clear(); settle = good = defTicks = 0; simTicks(8, 120); if (g.cap > g.top - 3) throw new AssertionError("steady light jump after spikes: " + g.cap);
          System.out.println("jump sizing ok"); }
        simTicks(10, 90); if (g.cap != g.top || g.floorLvl != Integer.MIN_VALUE || g.failLvl != Integer.MIN_VALUE && g.failLvl == g.top) throw new AssertionError("light jump undone: " + g.cap + " floor " + g.floorLvl);
        { // a domain whose raise never helps: remembered per game, the busy other one goes first; one that helps clears it
          for (Dom d : doms) learn.remove(sKey + ".raise." + d.name);
          Dom lit = doms.get(0); java.util.function.IntConsumer lagOnce = f -> { for (Dom d : doms) { d.cap = d.floorLvl = 2; d.park = 0; d.util = 0.2; d.heavyLvl = d.lightLvl = Integer.MIN_VALUE; d.floorRetry = Long.MAX_VALUE; d.probeAt = Long.MAX_VALUE / 4; } lit.util = 0.95; g.util = 0.7;
              noHelp.clear(); noHelpAt = 0; noGain = 0; raised.clear(); raiseHold = lastRaisedAt = holdUntil = 0; lastLowered = null; lowAlso.clear(); settle = good = defTicks = 0; hitchAt.clear(); simTicks(6, f); };
          lagOnce.accept(100); if (lit.cap <= 2 || g.cap != 2) throw new AssertionError("raise pick: " + lit.cap + "/" + g.cap); simTicks(14, 100);
          int[] rr = raiseRec(lit); if (rr[0] != 1) throw new AssertionError("useless raise not remembered: " + rr[0]);
          learn.setProperty(sKey + ".raise." + lit.name, "3,0"); lagOnce.accept(100); if (lit.cap != 2 || g.cap <= 2) throw new AssertionError("known useless raise picked: " + lit.cap + "/" + g.cap);
          simTicks(8, 120); if (raiseRec(g)[1] != 1) throw new AssertionError("helpful raise not remembered");
          for (Dom d : doms) { learn.remove(sKey + ".raise." + d.name); learn.remove(sKey + ".jmp." + d.name); d.probeAt = 0; } System.out.println("raise memory ok"); }
            { long sv = recLastFrame; int sf = recRowFrames, sw = recRowWorst; int[] sh = ftHist.clone(); recLastFrame = 0; recRowFrames = 0; Arrays.fill(ftHist, 0); long[] fr = new long[127]; // history: 10 s at 60 fps, two starts
              for (int k = 0; k < 20; k++) { if (k == 10) recLastFrame = 0; for (int q = 0; q < 127; q++) fr[q] = 5_000_000_000L + (k * 30 + q) * 16_666_667L; recFrames(fr); }
              if (recRowFrames != 18 * 30) throw new RuntimeException("history frames " + recRowFrames); if (lowFps(ftPct(ftHist, 0.99), 60) > 60) throw new RuntimeException("history low above average"); if (lowFps(33, 60) < 29 || lowFps(33, 60) > 31) throw new RuntimeException("history low");
              recLastFrame = sv; recRowFrames = sf; recRowWorst = sw; System.arraycopy(sh, 0, ftHist, 0, sh.length); System.out.println("history frames ok"); }
        // clocks all at top, still lagging: memory floor up one step; no fps gain in 3 s: back to scaling and blocked
        for (Dom d : doms) { d.cap = d.floorLvl = d.top; d.park = 0; d.util = 1.0; d.heavyLvl = Integer.MIN_VALUE; }
        noHelp.clear(); noHelpAt = 0; noGain = 0; raised.clear(); raiseHold = lastRaisedAt = 0; lastLowered = null; ddrLvl = 0; ddrUp = false; ddrBlock = ddrAt = 0; settle = good = defTicks = 0;
        simTicks(2, 90); if (ddrLvl != 1) throw new AssertionError("ddr up: " + ddrLvl);
        simTicks(20, 90); if (ddrLvl != 0 || ddrBlock <= testMs) throw new AssertionError("ddr back: " + ddrLvl);
        ddrBlock = 0;
        { // floors never sit above the clocks that held: loaded floors clamp to the saved caps; a held step under the floor moves it down
          StringBuilder fb = new StringBuilder(); for (Dom d : doms) fb.append(d.f[2]).append(','); fb.append("0,0,0,0,0,0"); for (Dom d : doms) fb.append(',').append(d.top);
          learn.setProperty("x.ftest@60", fb.toString()); initCaps("x.ftest", 60); learn.remove("x.ftest@60");
          for (Dom d : doms) if (d.cap != 2 || d.floorLvl != 2) throw new AssertionError("floor clamp " + d.name + " cap " + d.cap + " floor " + d.floorLvl);
          for (Dom d : doms) { d.cap = 4; d.floorLvl = 4; d.util = 0.5; } g.cap = 3; g.floorLvl = 5; lastLowered = g; lastLoweredAt = testMs - 9000; lowAlso.clear(); settle = good = defTicks = 0; holdUntil = Long.MAX_VALUE / 4;
          simTicks(1, 120); if (g.floorLvl != 3) throw new AssertionError("floor follows held step: " + g.floorLvl); holdUntil = 0; }
        sceneTest();
        { // emulator: a cluster reading light while its migrating emulation thread is near a full core is never lowered under that thread
          String p0 = sPkg, k0 = sKey; sPkg = sKey = "me.magnum.melonds.ctltest"; target = curHz = 60; emuLagAt = 0;
          for (Dom d : doms) { d.cap = d.top; d.park = 0; d.floorLvl = d.failLvl = d.heavyLvl = d.lightLvl = Integer.MIN_VALUE; d.util = 0.05; d.okU = 0.85; d.tceil = d.top; d.floorRetry = 0; d.thrAt = 0; d.thrWin = 0; d.thrF = d.thrPrev = 0; d.obsPrev = d.obsF = 0; d.obsAt = 0; }
          Dom m = doms.get(1); int e = m.top - 2; m.cap = e; m.util = 0.33; m.avgF = m.f[e];
          settle = good = defTicks = 0; holdUntil = raiseHold = lastRaisedAt = lastLowerAt = soloUntil = lightBlock = 0; lastLowered = null; raised.clear(); lowAlso.clear(); hitchAt.clear();
          int need = m.idxAtLeast((long) (0.7 * m.f[e] / 0.85));
          for (int i = 0; i < 240; i++) { m.thr(0.7 * m.f[e], testMs + 250); m.util = 0.33; simTicks(1, 60); if (m.effCap() < need) throw new AssertionError("emu thread floor: " + m.f[m.effCap()] + " < " + m.f[need]); }
          int held = m.effCap(); if (held > need + 1) throw new AssertionError("emu thread floor too high: " + held + " vs " + need);
          testMs += 31000; m.util = 0.05; for (int i = 0; i < 240; i++) simTicks(1, 60); // thread gone 30 s: back to load-based lowering
          if (m.effCap() >= need) throw new AssertionError("emu floor never released: " + m.effCap());
          sPkg = p0; sKey = k0; for (Dom d : doms) { d.thrAt = 0; d.thrWin = 0; d.thrF = d.thrPrev = 0; d.avgF = 0; }
          System.out.println("emu thread floor ok"); }
        sPkg = sp; sKey = sk; testMs = 0; testFrames = null; cfg.clear(); cfg.putAll(c0); target = 0; raised.clear(); lastLowered = null; searching = false;
        for (Dom d : doms) { d.cap = d.top; d.park = 0; d.floorLvl = d.failLvl = d.heavyLvl = d.lightLvl = Integer.MIN_VALUE; d.util = 0; d.okU = 0.85; d.tceil = d.top; }
        lightBlock = lightAt = 0; lightTicks = 0; holdUntil = raiseHold = soloUntil = 0; lowAlso.clear();
    }
    // ---- scene profiles (per game per Hz, gov_learn.prop <key>@<hz>.scene = heavy levels;light levels): a step down that held
    // is remembered as light when the load is under 70% of what the heavy clocks give, else heavy; a raise that held is heavy
    static long lightAt, lightBlock; static int lightTicks, lightFails;
    static void setLvl(Dom d, int l) { d.cap = Math.max(0, Math.min(d.top, l)); d.park = l < 0 ? Math.min(d.maxPark, -l) : 0; }
    static boolean lightScene() {
        boolean any = false;
        for (Dom d : doms) { if (d.heavyLvl == Integer.MIN_VALUE) continue; any = true; if (d.util * d.f[d.effCap()] >= 0.7 * d.f[Math.max(0, d.heavyLvl)]) return false; }
        return any;
    }
    // the light levels are below where we are and today's load fits under them at the game's learned load
    static boolean fitsLight() {
        boolean lower = false;
        for (Dom d : doms) {
            if (d.lightLvl == Integer.MIN_VALUE || d.lvl() <= d.lightLvl) continue;
            if (d.util * d.f[d.effCap()] > d.okU * d.f[Math.max(0, d.lightLvl)]) return false;
            lower = true;
        }
        return lower;
    }
    static boolean toHeavy(long ms) {
        boolean ch = false;
        for (Dom d : doms) if (d.heavyLvl != Integer.MIN_VALUE && d.lvl() < d.heavyLvl && d.util >= 0.1) { // an idle domain's clock isn't what the scene needs (DroidDeck: prime 0% busy, pulled to max every minute)
            int to = Math.min(d.heavyLvl, Math.max(d.lvl() + 1, needIdx(d, d.util >= 0.9 ? 0.5 : 0.6))); // only what the load needs (60%; saturated = 2x clock): learned heavy levels can be stale highs (Mupen mid 614 -> 2707)
            setLvl(d, to); ch = true;
            if (d.lvl() > d.floorLvl) { d.floorLvl = d.lvl(); d.floorUtil = d.util; } d.failLvl = d.lvl(); d.floorRetry = Math.max(d.floorRetry, ms + 120000); // drifting under heavy lagged: hold it 2 min
        }
        if (!ch) return false;
        // light clocks that lag within a minute were too low for this game: nudge them 1 step toward heavy and back off
        // 30 s, 60 s, 2 min ... 10 min (measured: a fixed 30 s block made Warframe swing light <-> heavy every 30 s, a hitch each)
        boolean failed = lightAt > 0 && ms - lightAt < 60000;
        if (failed) { lightFails++; for (Dom d : doms) if (d.lightLvl != Integer.MIN_VALUE && d.heavyLvl != Integer.MIN_VALUE && d.lightLvl < d.heavyLvl) d.lightLvl++; }
        lightBlock = Math.max(lightBlock, ms + (failed || ms - lastLoweredAt < 8000 ? Math.min(600000L, 30000L << Math.min(5, Math.max(1, lightFails))) : 30000)); lightAt = 0; lightTicks = 0; // never shortens a back-off
        raised.clear(); lastLowered = null; lastRaisedAt = ms; holdUntil = ms + 10000; settle = 8; markDirty();
        log(sKey + " demanding area: heavy clocks " + capStr()); return true;
    }
    static void sceneTest() {
        for (Dom d : doms) {
            d.tceil = d.top; d.park = 0; d.cap = d.heavyLvl = d.top; d.lightLvl = 1; d.floorLvl = 2; d.floorRetry = Long.MAX_VALUE; d.floorUtil = 0; d.okU = 0.85; d.probeAt = Long.MAX_VALUE / 4; // no 30 s light retests here: simulated load doesn't follow the clock
            d.util = 0.8 * d.f[1] / d.f[d.top]; // fits under the light clocks
        }
        holdUntil = raiseHold = lightBlock = lightAt = 0; lastLowered = null; raised.clear(); settle = good = defTicks = lightTicks = 0;
        simTicks(40, 120); for (Dom d : doms) if (d.lvl() != 1) throw new AssertionError("light jump " + d.name + " " + d.lvl());
        for (Dom d : doms) d.util = 0.95; // lagging at the light clocks: saturated
        simTicks(10, 90); for (Dom d : doms) if (d.lvl() <= 1) throw new AssertionError("heavy jump " + d.name + " " + d.lvl());
        if (lightBlock - testMs < 50000) throw new AssertionError("light failed: longer block");
        for (Dom d : doms) if (d.lightLvl != 2) throw new AssertionError("light nudged up " + d.name + " " + d.lightLvl);
        for (Dom d : doms) d.util = 0.8 * d.f[1] / d.f[d.top];
        lightBlock = 0; holdUntil = 0; simTicks(40, 120); for (Dom d : doms) d.util = 0.95; simTicks(10, 90); // fails again: 2 min block
        if (lightBlock - testMs < 110000) throw new AssertionError("light backoff " + (lightBlock - testMs)); lightFails = 0; for (Dom d : doms) d.probeAt = 0;
    }
    static double okClamp(double u) { return Math.max(0.6, Math.min(0.95, u)); }
    // Light-load jumps (straight to 70% load), remembered per game + domain in gov_learn.prop <key>.jmp.<dom> = fails,holds.
    // Eden/Odyssey 2026-12-11: 30 of 50 jumps lagged within 10 s (gpu 6/7, cpu7 9/13, cpu3 13/21) = a stutter + a raise each time,
    // and bigFailAt only remembered it 2 min. Two fails more than holds: that domain steps 1-2 at a time in that game.
    static final Set<Dom> jumped = new HashSet<>();
    static int[] jumpRec(Dom d) { String[] v = learn.getProperty(sKey + ".jmp." + d.name, "0,0").split(","); try { return new int[]{Integer.parseInt(v[0]), Integer.parseInt(v[1])}; } catch (Exception e) { return new int[]{0, 0}; } }
    static boolean jumpOk(Dom d) { if (sKey == null) return true; int[] r = jumpRec(d); return r[0] < 2 || r[1] >= 2 * r[0]; } // each lag is a stutter: jumps stay only while at least 2 of 3 hold
    static void jumpResult(boolean ok) {
        if (sKey == null || jumped.isEmpty()) { jumped.clear(); return; }
        for (Dom d : jumped) { int[] r = jumpRec(d); if (ok) r[1] = Math.min(20, r[1] + 1); else r[0] = Math.min(20, r[0] + 1);
            learn.setProperty(sKey + ".jmp." + d.name, r[0] + "," + r[1]); if (!ok && !jumpOk(d)) log(sKey + " " + d.name + ": light-load jumps keep lagging here, steps down 1-2 at a time now"); }
        jumped.clear(); save(learn, D + "/gov_learn.prop");
    }
    // Raises, remembered the same way (<key>.raise.<dom> = fails,helps; only single-domain raises for an fps drop, so the result is that
    // domain's). A domain that failed 3 times more than it helped isn't the first choice again when another one has work to do: cpu0 alone was
    // raised and taken back over and over while the GPU or a faster cluster was the limit, 3-6 s of lag each time.
    static int[] raiseRec(Dom d) { String[] v = learn.getProperty(sKey + ".raise." + d.name, "0,0").split(","); try { return new int[]{Integer.parseInt(v[0]), Integer.parseInt(v[1])}; } catch (Exception e) { return new int[]{0, 0}; } }
    static boolean raiseUseless(Dom d) { if (sKey == null) return false; int[] r = raiseRec(d); return r[0] - r[1] >= 3; }
    static void raiseResult(boolean ok) {
        if (sKey == null || jankRaise || raised.size() != 1) return;
        Dom d = raised.get(0); int[] r = raiseRec(d); boolean was = raiseUseless(d);
        if (ok) { r[1] = Math.min(12, r[1] + 1); r[0] = Math.max(0, r[0] - 1); } else r[0] = Math.min(6, r[0] + 1); // one help weighs more: games and scenes change
        learn.setProperty(sKey + ".raise." + d.name, r[0] + "," + r[1]); if (!was && raiseUseless(d)) log(sKey + " raising " + d.name + " alone never helps here: others first from now on");
    }
    // lowest step where this domain's current work (util x clock) would sit at its learned okU
    static final Set<Dom> noHelp = new HashSet<>(); static long noHelpAt; // domains whose raise didn't lift fps just now
    // A busy prime in its top steps with the mid cluster parked/slow: the prime does all the work, so mid looks idle and gets parked,
    // so the prime must stay at the top = the costliest MHz on the chip. RotMG, same 60 fps: prime 3187 + mid parked ~8.2 W;
    // prime 2092-2227 + mid 1536-1785 ~7.0 W. With fps held: prime -3 steps, mid up to ~1.8 GHz; lag within 10 s undoes it (10 min block)
    static long rbAt, rbBlock, rbTry, rbKeep; static int rbFails; static Dom rbPrime, rbMid; static int rbPrimeCap, rbMidCap, rbMidPark, rbMidLvl, rbMidFloor, rbBaseN, rbN; static long rbMidRetry;
    // power judges it (user 2026-12-13): a light realm in RotMG had mid lowered to 729 at 24%, then pulled back to 1785 and held 10 min.
    // Average battery draw (EMA, steady ticks) before vs the trial's 3-10 s: kept only at >= 5% less; unmeasurable (charging) = as before
    static double rbBase = -1, rbFrom, rbSum, testPw = -2;
    static void rbUndo() { rbPrime.cap = rbPrimeCap; rbMid.cap = rbMidCap; rbMid.park = rbMidPark; rbMid.floorLvl = rbMidFloor; rbMid.floorRetry = rbMidRetry; }
    static boolean rebalance(long ms) {
        double pw = testPw > -2 ? testPw : powerNow();
        if (rbAt == 0) { if (pw <= 0) { rbBase = -1; rbBaseN = 0; } else { rbBase = rbBase <= 0 ? pw : rbBase * 0.95 + pw * 0.05; rbBaseN++; } }
        else if (ms - rbAt >= 3000 && pw > 0) { rbSum += pw; rbN++; }
        if (rbAt > 0 && rbPrime != null && ms - rbAt > 10000 && rbFrom > 0 && rbN >= 8 && rbSum / rbN > rbFrom * 0.95) { // no real saving: back, 10 min
            rbUndo(); rbAt = 0; rbKeep = 0; rbBlock = ms + 600000; holdUntil = ms + 4000; good = 0; settle = 4; markDirty();
            log(sKey + String.format(" rebalance saved no power (%.1f W vs %.1f W): back to ", rbSum / rbN, rbFrom) + capStr()); return true;
        }
        if (rbAt > 0 && rbPrime != null && ms - rbAt > 10000) { // held 10 s: demanding areas start from this split too (heavy clocks had the prime at its top)
            rbPrime.heavyLvl = Math.min(rbPrime.heavyLvl, rbPrime.lvl()); rbMid.heavyLvl = Math.max(rbMid.heavyLvl, rbMid.lvl()); rbAt = 0; rbFails = 0; saveCaps(); log(sKey + (rbN > 0 && rbFrom > 0 ? String.format(" rebalance held (%.1f W vs %.1f W): heavy clocks now ", rbSum / rbN, rbFrom) : " rebalance held: heavy clocks now ") + rbPrime.name + " " + rbPrime.f[Math.max(0, rbPrime.heavyLvl)] / 1000 + ", " + rbMid.name + " " + rbMid.f[Math.max(0, rbMid.heavyLvl)] / 1000); }
        if (doms.size() < 3 || ms < rbBlock || ms - rbTry < 180000 || ms < holdUntil || good < 12) return false;
        if (lastLowered != null || ms - lastLoweredAt < 10000) return false; // a step down still on trial: its lag would be blamed on the rebalance (RotMG: mid 2457 -> 1056 then rebalance 4 s later, 'rebalance lagged')
        Dom pr = null, mid = null; for (Dom d : doms) if (!d.gpu && (pr == null || d.cpus[0] > pr.cpus[0])) pr = d;
        for (Dom d : doms) if (!d.gpu && d != pr && (mid == null || d.cpus[0] > mid.cpus[0])) mid = d;
        if (pr == null || mid == null || pr.util < 0.85 || pr.park > 0 || pr.effCap() < pr.top - 1) return false;
        int mt = 0; while (mt < mid.top && mid.f[mt] < 1785600) mt++;
        if (mid.parkEff() == 0 && mid.effCap() >= mt) return false; // mid already helps
        rbTry = rbAt = ms; rbPrime = pr; rbMid = mid; rbPrimeCap = pr.cap; rbMidCap = mid.cap; rbMidPark = mid.park; rbMidFloor = mid.floorLvl; rbMidRetry = mid.floorRetry;
        rbFrom = rbBaseN >= 20 ? rbBase : -1; rbSum = 0; rbN = 0; // 5 s of steady draw before, else unjudged
        pr.cap = Math.max(0, pr.effCap() - 3); mid.park = 0; mid.cap = Math.max(mid.effCap(), mt); mid.floorLvl = Math.max(mid.floorLvl, mt); rbMidLvl = mt; mid.floorRetry = ms + 600000; lastLowered = null; rbKeep = ms + 600000; holdUntil = ms + 12000; good = 0; settle = 4; markDirty(); // no lowering in the 10 s trial; mid not probed below it for 10 min (a light-load probe dropped it to 729 the same tick = the lag that undid it); mid held there 10 min: parking it again would push the work back onto the prime
        log(sKey + " rebalance: prime's top steps cost the most, mid helps instead " + capStr()); return true;
    }
    static int needIdx(Dom d) { return needIdx(d, 1); }
    static int needIdx(Dom d, double cap) { double w = d.util * d.f[d.effCap()], u = Math.min(d.okU, cap); for (int i = 0; i <= d.top; i++) if (w / d.f[i] <= u) return i; return d.top; }
    static int jumpIdx(Dom d) { return Math.max(needIdx(d, 0.7), d.idxAtLeast((long) (d.peakWork() / 0.85))); } // where a big step down may land: 70% load now, and the heaviest moment of the last seconds still under 85%
    // CPU- vs GPU-bound, learned per game (gov_learn.prop <key>.bound, -100 CPU .. +100 GPU): only ticks where exactly one
    // side is busy (>= 85%) move it, so menus and light scenes keep what heavy scenes taught; ~12 s to swing
    static double bound; static String boundStr = "mixed";
    static String boundName() { return bound > 0.3 ? "GPU-bound" : bound < -0.3 ? "CPU-bound" : "mixed"; }
    static void learnBound() {
        double c = 0; for (Dom d : doms) if (!d.gpu) c = Math.max(c, d.util);
        boolean cb = c >= 0.85, gb = gpuDom.util >= 0.85;
        if (cb == gb && !cb) return;
        bound += ((gb && !cb ? 1 : cb && !gb ? -1 : 0) - bound) * 0.02;
        String n = boundName();
        if (!n.equals(boundStr)) { boundStr = n; log(sKey + " now " + n + " (" + Math.round(bound * 100) + ")"); }
    }
    // the domain that limits the frame: the GPU, or the busiest CPU cluster; null when mixed or no game
    static Dom bottleneck() {
        if (sPkg == null || Math.abs(bound) <= 0.3) return null;
        if (bound > 0) return gpuDom;
        Dom b = null; for (Dom d : doms) if (!d.gpu && (b == null || d.util > b.util)) b = d; return b;
    }
    static final ArrayDeque<Long> hitchAt = new ArrayDeque<>();
    // load a domain would have at the target rate: busy 85% at 40 fps = 128% at 60. Raw load hid the limiter (Azahar MK7: GPU at its
    // lowest step 81-88% busy at 40 fps, never raised; CPU at max didn't help, 'app-limited' locked 30)
    static double need(Dom d) { return d.util * Math.min(2.0, target / (double) Math.max(1, Math.min(fps, target))); } // at most 2x: a loading stall (0-5 fps) isn't every domain saturated
    static boolean canRaise(Dom d) { return d.park > 0 || d.cap < Math.min(d.top, d.ceil()); }
    // nothing helped 3 times: only a clean tier (60/40/30/20/15) is a real limit, e.g. a 30 fps menu; the clocks stay
    static void appLimited() {
        if (ddrUp || ++noGain < 3) return; // a memory floor on trial: judged first
        if (sKey != null && sKey.contains("#fg")) { noGain = 0; return; } // frame generation: output = game fps x n, not a clean tier; a lower target let clocks sink (Roblox 2x held at 96)
        noGain = 0;
        // ran at full rate within a minute: the lower tier is our clocks (Azahar MK7: a multi-domain step down lagged, raises picked the
        // wrong domains, 'app-limited' set 30 and lowering then held exactly 30). Keep the target, keep raising
        long ms = testMs > 0 ? testMs : System.currentTimeMillis(); if (ms - fullAt < 60000) return;
        int t = snap(avgFps(8), curHz);
        if (t > 0 && t < target) { target = t; limAt = ms; log(sKey + " target " + t + " (app-limited)"); osd(nameOf(sPkg) + " runs at " + t + " fps here, holding that"); }
    }

    static long fullAt, limAt; static int runT, runN; static String runK;
    static int peakFps() { ArrayList<Integer> a = new ArrayList<>(); try { for (int f : fpsHist) if (f > 0) a.add(f); } catch (RuntimeException e) { } // the game's usual rate: median of the non-zero samples (paused = 0s, loading screens spike)
        if (a.isEmpty()) return 0; Collections.sort(a); return a.get(a.size() / 2); }
    static double avgFps(int n) { double a = 0; int k = 0; for (Iterator<Integer> it = fpsHist.descendingIterator(); it.hasNext() && k < n; k++) a += it.next(); return k == 0 ? 0 : a / k; }

    // thermal guard: the limit (80 C default) is a ceiling, not a target. From limit-2: mid/prime/GPU ceilings -1 step every
    // 3 s; at the limit: every 1 s and little too. Fan is full from limit-6 in a game (limit-3 otherwise). Once it cools the ceilings that got it there are
    // held for the game session (control0 lifts one step only on lag below limit-5); they all come back after the session.
    static long tStepAt, tHistAt; static int tLimit = 80, t10 = -1, t10h = -1; // t10: temp ~10 s ago (rise rate)
    // sysHot: a "System" clocks game (Odin High) got near the limit: the module takes the clocks back and trims ceilings until the session ends
    static boolean sysHot;
    static boolean hot() { return temp >= tLimit - 2; } // trimming right now: don't learn/save these caps
    // Clocks "System" (user 2026-12-07, DroidDeck): the game runs on Android's own clock + thermal handling; the module keeps Hz, fps limit, fan
    // gov_user.prop <pkg>.park=0: never park cores for this app (user 2026-12-07: DroidDeck, Switch/Eden)
    // Thor Manager's Autopilot rows: CPU / GPU auto | cool | max (old `.perf=max` still means both on Max), `.park=0` = all cores on, `.mem=0` = no game priority
    static String cpuMode(String p) { return p == null ? "auto" : user.getProperty(p + ".cpu", "max".equals(user.getProperty(p + ".perf")) ? "max" : "auto"); }
    static String gpuMode(String p) { return p == null ? "auto" : user.getProperty(p + ".gpu", "max".equals(user.getProperty(p + ".perf")) ? "max" : "auto"); }
    static String domMode(Dom d) { return sPkg == null ? "auto" : d.gpu ? (ddRun() && ddPin ? "max" : gpuMode(sPkg)) : cpuMode(sPkg); } // DroidDeck holding its GPU at max: never capped below it by us (heat ceilings still apply)
    static boolean noPark() { String p = sPkg; return p != null && ("0".equals(user.getProperty(p + ".park")) || DD.equals(p)); } // DroidDeck sets the game's cores itself (gameCpus affinity)
    static boolean sysClocks() { return sPkg != null && sysFor(sPkg); }
    // emulators on Auto run on AYN's clocks (user 2026-12-12: melonDS slowed down with crackling sound while showing 60 fps): an emulator
    // keeps presenting 60 fps when its emulation falls behind, so tuning by presented fps starves it. Cool/Max on the CPU or GPU row still apply.
    static boolean sysFor(String p) { return "system".equals(user.getProperty(p + ".perf")); } // emulators on Auto are tuned too, with their sound as the lag signal (emuAudioLoop)
    static boolean emuS() { String p = sPkg; return p != null && EMU.matcher(p).find(); }
    // Emulators keep presenting 60 fps while the emulation falls behind, so fps can't show their slowdowns (user 2026-12-12: melonDS
    // slowed with crackling sound at "60 fps"). The crackle itself can: AudioFlinger counts underruns per track (frames it had to fill
    // with silence because the app wrote too late). Once a second (~50 ms dumpsys, own thread): the emulator's tracks' underrun growth;
    // more than 20 ms of silence in a second, twice in a row = lag, handled like a stutter streak (raise, hold that level as the floor).
    static volatile long emuLagAt; static Thread emuAudT;
    // the emulation thread: an emulator does one frame's work per 1/60 s on one thread; near 100% of its core it can't keep up
    // (melonDS race starts, Platinum's first 30 s after a save loads = JIT and heavy scenes at clocks lowered in menus). Seen
    // before the sound breaks, and it names the cluster: >= 90% = lag (2 steps up), >= 75% = that cluster isn't lowered
    static volatile int emuThrPct, emuThrCpu = -1; static final Map<String, Long> emuJif = new HashMap<>();
    static boolean emuHot(Dom d) { if (emuThrPct < 75 || d.gpu || d.cpus == null) return false; for (int c : d.cpus) if (c == emuThrCpu) return true; return false; }
    static int jifPct(long dj, long dtMs) { return (int) Math.round(dj * 1000.0 / dtMs); } // jiffies are 1/100 s: dj over dtMs ms as % of one core (x10 too many read 58% as 580% = always "at its limit")
    static int[] emuThread(String pid, long dtMs) { // busiest thread: {percent of one core over dtMs, its last CPU}
        int best = 0, cpu = -1; File[] ts = new File("/proc/" + pid + "/task").listFiles(); if (ts == null) return new int[]{0, -1};
        Map<String, Long> seen = new HashMap<>();
        for (File t : ts) { String st = read(t + "/stat"); if (st == null) continue; int e = st.lastIndexOf(')'); if (e < 0) continue; String[] f = st.substring(e + 2).split(" "); if (f.length < 37) continue;
            long j = num(f[11], 0) + num(f[12], 0); String k = pid + "/" + t.getName(); seen.put(k, j); Long was = emuJif.get(k);
            if (was != null && dtMs > 0) { int pc = jifPct(j - was, dtMs); if (pc > best) { best = pc; cpu = (int) num(f[36], -1); } } } // 100 jiffies/s: x10 = 1000 ms
        emuJif.keySet().removeIf(k -> k.startsWith(pid + "/")); emuJif.putAll(seen); return new int[]{Math.min(100, best), cpu}; }
    // a frozen game's sound track can come back dead: AudioFlinger drops the starving track from its mixer while the game is
    // stopped and the game's AudioTrack thread then waits in obtainBuffer forever (ARMSX2 2026-12-12: track state A, Active no,
    // server position frozen, game at 61 fps, silent). Only a new track fixes it; restarting audioserver makes every app rebuild its tracks
    static volatile java.util.Set<String> audBefore = new HashSet<>();
    static Map<String, String> audTracks(String dump, String pids, boolean activeOnly) { // track id -> "active state server" for these pids
        Map<String, String> m = new HashMap<>(); java.util.Set<String> ps = new HashSet<>(Arrays.asList(pids.trim().split(" ")));
        for (String l : dump.split("\n")) { String[] t = l.trim().split("\\s+"); if (t.length < 23) continue;
            for (int i = 1; i <= 2; i++) if (t[i].equals("yes") || t[i].equals("no")) { if (ps.contains(t[i + 1]) && (!activeOnly || t[i].equals("yes"))) m.put(t[i - 1], t[i] + " " + t[i + 4] + " " + t[i + 16]); break; } }
        return m; }
    static boolean audStuck(java.util.Set<String> before, Map<String, String> a, Map<String, String> b) { // a track that played before the freeze, still "active" but out of the mixer and not moving
        for (String id : before) { String x = a.get(id), y = b.get(id); if (x != null && x.equals(y) && x.startsWith("no A ")) return true; } return false; }
    static void audCheck(String pkg, String pids) {
        java.util.Set<String> before = audBefore; audBefore = new HashSet<>(); if (before.isEmpty()) return;
        new Thread(() -> { try {
            Thread.sleep(3000); if (paused || !sbPids.isEmpty()) return;
            Map<String, String> a = audTracks(sh("dumpsys media.audio_flinger"), pids, false); Thread.sleep(1500);
            Map<String, String> b = audTracks(sh("dumpsys media.audio_flinger"), pids, false);
            if (paused || !sbPids.isEmpty() || !audStuck(before, a, b)) return;
            if (System.currentTimeMillis() - audFixAt < 600000) { log(appName(pkg) + " sound stuck after the freeze, audioserver restarted < 10 min ago: not again"); return; } // a misread must never loop restarts (every app's sound drops)
            audFixAt = System.currentTimeMillis(); log(appName(pkg) + " sound stuck after the freeze (track out of the mixer): restarting audioserver"); sh("killall audioserver");
        } catch (Throwable t) { log("sound check: " + t); } }, "audCheck").start(); }
    static volatile long audFixAt;
    // A playing AudioTrack frozen with its process (SIGSTOP) drops out of AudioFlinger's mixer and stays silent after the thaw; only an
    // audioserver restart brought it back. Root cause, not symptom: pause the game's playing players through Android's own player
    // interface first (AudioPlaybackConfiguration.getPlayerProxy() -> IPlayer.pause, what AudioService itself drives; system API, allowed
    // for root), freeze only once AudioService reports them paused, and start exactly those again after the thaw. audCheck stays as fallback.
    static final Set<Integer> audHeld = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static final int PLAYER_STARTED = 2, PLAYER_PAUSED = 3; // AudioPlaybackConfiguration.PLAYER_STATE_*
    static java.util.concurrent.Callable<List<Object>> cfgHook; // tests: fake AudioPlaybackConfigurations
    @SuppressWarnings("unchecked") static List<Object> playerCfgs() throws Exception { if (cfgHook != null) return cfgHook.call(); Object am = audioMgr(); return (List<Object>) am.getClass().getMethod("getActivePlaybackConfigurations").invoke(am); }
    static int pcInt(Object c, String m) throws Exception { return (Integer) c.getClass().getMethod(m).invoke(c); }
    static void pcProxy(Object c, String m) throws Exception { Object p = c.getClass().getMethod("getPlayerProxy").invoke(c); if (p == null) throw new IllegalStateException("no player proxy (not privileged)"); p.getClass().getMethod(m).invoke(p); }
    static Set<Integer> pidSet(String pids) { Set<Integer> s = new HashSet<>(); for (String x : pids.trim().split("\\s+")) if (!x.isEmpty()) s.add((int) num(x, -1)); return s; }
    static void audHold(String pids) {
        if (ctx == null && cfgHook == null) return; Set<Integer> ps = pidSet(pids);
        try {
            for (Object c : playerCfgs()) if (ps.contains(pcInt(c, "getClientPid")) && pcInt(c, "getPlayerState") == PLAYER_STARTED) { pcProxy(c, "pause"); audHeld.add(pcInt(c, "getPlayerInterfaceId")); }
            if (audHeld.isEmpty()) return;
            long t0 = System.currentTimeMillis(); boolean playing = true; // IPlayer.pause is one-way: confirm before freezing (bounded: a game that ignores it just freezes as before)
            while (playing && System.currentTimeMillis() - t0 < 500) { playing = false; for (Object c : playerCfgs()) if (audHeld.contains(pcInt(c, "getPlayerInterfaceId")) && pcInt(c, "getPlayerState") == PLAYER_STARTED) playing = true; if (playing) Thread.sleep(20); }
            log("audio: paused " + audHeld.size() + " player(s) before the freeze" + (playing ? ", not all confirmed in 500 ms" : ""));
        } catch (Throwable t) { log("audio hold failed (falls back to the stuck-track check): " + (t instanceof InvocationTargetException ? t.getCause() : t)); }
    }
    static void audRelease() {
        if (audHeld.isEmpty()) return; int n = 0;
        try { for (Object c : playerCfgs()) if (audHeld.contains(pcInt(c, "getPlayerInterfaceId")) && pcInt(c, "getPlayerState") == PLAYER_PAUSED) { pcProxy(c, "start"); n++; } // only ours, still paused: the game's own pauses stay
              log("audio: started " + n + " of " + audHeld.size() + " held player(s)"); }
        catch (Throwable t) { log("audio release failed: " + (t instanceof InvocationTargetException ? t.getCause() : t)); }
        finally { audHeld.clear(); }
    }
    static long emuUnder(String dump, java.util.Set<String> pids, int[] sr) { long u = -1; // sum of the pids' tracks' Underruns column (-1: none active)
        for (String l : dump.split("\n")) { String[] t = l.trim().split("\\s+"); if (t.length < 23) continue;
            for (int i = 1; i <= 2; i++) if (t[i].equals("yes") || t[i].equals("no")) { if (pids.contains(t[i + 1])) { if (t[i].equals("yes")) u = Math.max(u, 0) + num(t[i + 20], 0); else if (u < 0) u = -2; sr[0] = Math.max(sr[0], (int) num(t[i + 8], 0)); } break; } }
        return u < 0 ? -1 : u; }
    // v5.6 sound fix (known issue 5.5.0: sound cut out, came back by itself): the governor lowers clocks until the FRAME RATE says
    // stop, but a game's audio thread (and AudioFlinger's mixer, which runs ThorDsp's effect) can starve first at the lowered clocks:
    // the track runs dry = silence, and only a later raise brought it back. This watch used to run for emulators only; now every game
    // session: the game's tracks running dry, or the speaker mixer itself underrunning, is lag (audLagAt -> clocks up), checked every
    // 2 s outside emulators. A game that underruns even at full clocks (its own bug) is left alone after 5 such tries (no heat for nothing)
    static volatile long audLagAt; static volatile boolean audNoHelp;
    static long mixUnder(String dump) { long u = 0; boolean on = false; // underruns of the output threads that are playing (Standby: no)
        for (String l : dump.split("\n")) { String t = l.trim(); if (t.startsWith("Output thread")) on = false; else if (t.startsWith("Standby:")) on = t.endsWith("no");
            else if (on && t.startsWith("numTracks=")) { int i = t.indexOf("underruns="); if (i >= 0) u += num(t.substring(i + 10).split(" ")[0], 0); } }
        return u; }
    static boolean allTop() { for (Dom d : doms) if (!d.gpu && d.effCap() < Math.min(d.top, d.ceil())) return false; return true; }
    static void emuAudioLoop() {
        long last = -1, quiet = 0, logAt = 0, logT = 0, pidAt = 0, thrAt = 0, lastAt = 0, mixLast = -1; int bad = 0, tick = 0, topTries = 0; String lp = null, mpid = ""; java.util.Set<String> pids = new HashSet<>();
        while (true) try {
            Thread.sleep(1000); long ms = System.currentTimeMillis(); String p = sPkg;
            if (p == null || paused || wantPause || standby || !scrOn || !sbPids.isEmpty()) { last = -1; mixLast = -1; bad = 0; quiet = ms + 3000; emuThrPct = 0; emuJif.clear(); thrAt = 0; if (p == null) { lp = null; audNoHelp = false; topTries = 0; } continue; } // track restarts after a pause or wake underrun once
            boolean emu = EMU.matcher(p).find(); if (!emu && (++tick & 1) == 1) continue; // other games: every 2 s (one dumpsys each)
            if (!p.equals(lp) || ms - pidAt > 10000) { if (!p.equals(lp)) { lp = p; last = -1; mixLast = -1; quiet = ms + 5000; audNoHelp = false; topTries = 0; } pids = new HashSet<>(Arrays.asList(pidsOf(p).split(" "))); pidAt = ms;
                mpid = ""; for (String q : pids) { String c = q.isEmpty() ? null : read("/proc/" + q + "/cmdline"); if (c != null && (c.indexOf('\0') >= 0 ? c.substring(0, c.indexOf('\0')) : c).trim().equals(p)) { mpid = q; break; } } }
            if (emu && !mpid.isEmpty() && !new File("/proc/" + mpid).exists()) { pidAt = 0; mpid = ""; } // main process gone: rescan next second
            if (emu) { String mp = mpid; if (!mp.isEmpty()) { /* 2026-12-19: main pid kept from the 10 s scan (was a full /proc scan, ~800 cmdline reads, every second) */ int[] th = emuThread(mp, thrAt > 0 ? ms - thrAt : 0); thrAt = ms; emuThrPct = th[0]; emuThrCpu = th[1];
                for (Dom dm : doms) if (!dm.gpu && dm.avgF > 0) for (int c : dm.cpus) if (c == th[1]) dm.thr(th[0] / 100.0 * dm.avgF, ms);
                if (th[0] >= 90 && ms >= quiet) { emuLagAt = ms; if (ms - logT > 60000) { logT = ms; log(sKey + " emulation thread " + th[0] + "% busy on cpu" + th[1] + ": at its limit, raising clocks"); } } } }
            int[] sr = {0}; String dump = sh("dumpsys media.audio_flinger"); long u = emuUnder(dump, pids, sr), mu = mixUnder(dump);
            double secs = lastAt > 0 ? Math.max(1, (ms - lastAt) / 1000.0) : 1; lastAt = ms;
            long dm = mixLast >= 0 && mu >= mixLast ? mu - mixLast : 0; mixLast = mu; // the mixer feeding the speaker missed its slot (dm per interval)
            if (u < 0 && dm == 0) { last = -1; bad = Math.max(0, bad - 1); continue; }
            long d = u >= 0 && last >= 0 ? Math.round((u - last) / secs) : 0; last = u;
            boolean dry = d > Math.max(240, sr[0] / 100), mixDry = dm / secs >= 2;
            if (ms < quiet || !dry && !mixDry) { bad = Math.max(0, bad - 1); continue; } // 10 ms of silence a second (melonDS averaged ~20 ms/s while slowing down; 20 ms never fired)
            if (++bad >= 2) {
                if (emu) { emuLagAt = ms; if (ms - logAt > 60000) { logAt = ms; log(sKey + " emulator sound running dry (" + d + " frames/s" + (mixDry ? ", mixer " + dm + " underruns" : "") + "): emulation is behind, raising clocks"); } }
                else if (!audNoHelp) {
                    if (allTop() && ++topTries >= 5) { audNoHelp = true; log(sKey + " sound underruns even at full clocks: not the clocks, audio watch off for this session"); continue; }
                    audLagAt = ms; if (ms - logAt > 60000) { logAt = ms; log(sKey + " sound breaking up (" + (dry ? d + " frames/s short" : "") + (dry && mixDry ? ", " : "") + (mixDry ? "speaker mixer " + dm + " underruns" : "") + "): raising clocks"); }
                }
            }
        } catch (Throwable t) { log("emulator audio watch: " + t); try { Thread.sleep(10000); } catch (InterruptedException e) { } }
    }
    static void thermalGuard(long ms, int limit) {
        tLimit = limit;
        if (sPkg == null) sysHot = false;
        else if (sysClocks() && !sysHot && temp >= limit - 4) { sysHot = true; log(sPkg + " hot " + temp + "C under Odin High: module takes the clocks to stay under " + limit + "C"); }
        if (sysClocks() && !sysHot) { boolean ch = false; for (Dom d : doms) if (d.tceil < d.top) { d.tceil = d.top; ch = true; } if (ch) markDirty(); return; }
        if (ms - tHistAt >= 10000) { t10 = t10h; t10h = temp; tHistAt = ms; }
        boolean rising = t10 >= 0 && temp >= limit - 4 && temp - t10 >= 2; // climbing 2 C per 10 s this close: trim before it gets there
        // heat never changes the refresh rate (the game's own setting): only the clock ceilings below come down
        boolean atLimit = temp >= limit;
        if (temp >= limit - 2 && ddrLvl > 0) { ddrLvl = 0; ddrUp = false; markDirty(); } // a memory floor is heat too
        if ((temp >= limit - 2 || rising) && ms - tStepAt > (atLimit ? 1000 : 3000)) {
            // below the limit the game's bottleneck is spared while the other clusters can still give (heat comes off what the frame doesn't need)
            Dom bn = bottleneck(); boolean spare = false;
            for (Dom d : doms) if (d != doms.get(0) && d != bn && d.effCap() > d.top / 3) spare = true;
            for (Dom d : doms) if (atLimit || d != doms.get(0) && (d != bn || !spare)) d.tceil = Math.max(d.top / 3, Math.min(d.tceil, d.cap) - 1);
            tStepAt = ms; markDirty(); log("thermal clamp " + temp + "C " + capStr()); osd('h', "Too hot (" + temp + "\u00b0C): capping clocks to stay under " + limit + "\u00b0C");
        } else if ((sPkg == null || sysHot) && temp < limit - 6 && ms - tStepAt > 10000) { // Auto game: cooled ceilings held; System game: clocks given back slowly
            boolean ch = false; for (Dom d : doms) if (d.tceil < d.top) { d.tceil++; ch = true; }
            if (ch) { tStepAt = ms; markDirty(); }
        }
    }

    // ---------------- top screen brightness vs heat: like the fan, a first defence before the clocks are trimmed at limit-2.
    // From limit-4 (76 C) the top panel's backlight comes down 5% every 3 s (to 40% at most); under limit-7 it goes back up 5%
    // every 3 s to your own brightness. Android/you changing brightness meanwhile becomes the new base. bl0 in gov.state = restore after a crash.
    static String BL0 = "/sys/class/backlight/panel0-backlight/brightness"; // not final: self-test points it at a file
    static String BL1 = "/sys/class/backlight/panel1-backlight/brightness"; // bottom panel; not final: self-test
    static double heatDim = 1; static long heatDimAt; static final long[] blW = {-1, -1}, blB = {-1, -1}; // per panel: our last write, your brightness
    static void topDim(long ms, boolean screen, int limit) {
        if (!screen) return; // Android writes 0 when off; nothing to do
        double was = heatDim;
        // both screens, fast (user 2026-12-07 "way faster"): down 10% per 250 ms (40% in 1.5 s), back up 10% per second
        if (temp >= limit - 4 && heatDim > 0.4 && ms - heatDimAt >= 250) { heatDim = Math.max(0.4, heatDim - 0.1); heatDimAt = ms; }
        else if (temp < limit - 7 && heatDim < 1 && ms - heatDimAt >= 1000) { heatDim = Math.min(1, heatDim + 0.1); heatDimAt = ms; }
        if (heatDim < 1 && was >= 1) { log("hot " + temp + "C: dimming both screens"); osd('h', "Too hot (" + temp + "°C): dimming screens and stick lights"); }
        dimPanel(0, BL0); dimPanel(1, BL1); dimLeds();
        if (heatDim >= 1 && was < 1) log("cooled " + temp + "C: screen brightness back"); // was logged every tick (4/s) while Thor Manager held the bottom dim
    }
    // thumbstick LEDs: the same setting the quick settings slider writes (Settings.System float 0-1, applied live by Odin)
    static final String LED = "led_light_brightness_percent"; static double ledW = -1, ledB = -1;
    static void dimLeds() {
        if (quiet || heatDim >= 1 && ledW < 0) return; // not dimmed: nothing to read (a settings read every tick) // self-test: never the real stick LEDs (each test run used to leave them 60% dimmer)
        double cur; try { cur = Double.parseDouble(getSys(LED)); } catch (Exception e) { return; }
        if (ledW < 0 || Math.abs(cur - ledW) > 0.001) ledB = cur; // not our value: your brightness
        if (heatDim < 1) {
            if (ledW < 0) { state.setProperty("led", String.valueOf(ledB)); save(state, D + "/gov.state"); }
            double want = Math.round(ledB * heatDim * 100) / 100.0;
            if (Math.abs(cur - want) > 0.001) putSys(LED, String.valueOf(want));
            ledW = want;
        } else if (ledW >= 0) { putSys(LED, String.valueOf(ledB)); ledW = -1; state.remove("led"); save(state, D + "/gov.state"); }
    }
    // ---------------- Ambient stick LEDs (`led_ambient`): each stick takes the dominant colour of its half of the top screen.
    // Cheap: a 16x9 capture twice a second (GPU scales it), eased writes at 5 Hz only when the colour moves, nothing while the
    // screen is off or standby is up. Odin's own format (OdinSettings t1.e): enable "1|0", brightness "1-R:G:B" pre-scaled.
    static final String[] LEDF = {"/sys/class/sn3112l/led/", "/sys/class/sn3112r/led/"};
    static volatile boolean scrOn = true; static boolean ambOn; static volatile boolean ledsOff; static int ambFails;
    static final float[][] ambCur = new float[2][3], ambTgt = new float[2][3]; static final int[][] ambW = {{-1, -1, -1}, {-1, -1, -1}};
    // ---------------- Stick light engine (v5.1): led_mode (game sessions: led_game unless "same")
    //   system = Odin's picker (hands off) | off | static (led_c1 left, led_c2 right; led_c3/led_c4 second zone if set) |
    //   breath | rainbow | cycle (c1..c4 in turn) | ambient (screen colours) | temp (green -> red to the limit) |
    //   battery (red -> green by charge) | fps (green on target, yellow, red when it drops)
    // led_link = right follows left; led_speed 1-10; warnings over any mode: led_lowbatt (< 15% on battery, red pulse),
    // led_heat (orange flash near the limit), led_charge (green breathing while charging, outside games). Brightness = Odin's
    // led_light_brightness_percent (led_bri in the app; heat dim scales it). Nothing while the screen is off or standby is up.
    static volatile boolean ledDark; static int battPctC = 100; static boolean battDis, battChg; static long battAt;
    static String ledMode() { String pg = sPkg != null ? user.getProperty(sPkg + ".led") : null; if (pg != null) return "auto".equals(pg) ? "ambient" : "dark".equals(pg) ? "off" : "pgame"; // per game (Thor Manager > Lights) beats the app's modes
        String g = sPkg != null ? cfg.get("led_game") : null; if (g != null && !g.isEmpty() && !"same".equals(g)) return g; String m = cfg.get("led_mode"); return m == null || m.isEmpty() ? "ambient" : m; }
    static int ledHex(String k, int def) { String v = cfg.get(k); if (v == null || v.isEmpty()) return def; try { return Integer.parseInt(v.replace("#", ""), 16) & 0xFFFFFF; } catch (Exception e) { return def; } }
    static int hsv(double h) { h = ((h % 360) + 360) % 360; double x = 1 - Math.abs(h / 60 % 2 - 1), r = 0, g = 0, b = 0;
        switch ((int) (h / 60)) { case 0: r = 1; g = x; break; case 1: r = x; g = 1; break; case 2: g = 1; b = x; break; case 3: g = x; b = 1; break; case 4: r = x; b = 1; break; default: r = 1; b = x; }
        return (int) Math.round(r * 255) << 16 | (int) Math.round(g * 255) << 8 | (int) Math.round(b * 255); }
    static int lmix(int a, int b, double f) { f = Math.max(0, Math.min(1, f)); int r = 0; for (int sh = 0; sh <= 16; sh += 8) r |= (int) Math.round(((a >> sh) & 255) + f * (((b >> sh) & 255) - ((a >> sh) & 255))) << sh; return r; }
    static int lscale(int c, double f) { return lmix(0, c, f); }
    static double wave(long ms, double period) { return 0.5 - 0.5 * Math.cos(2 * Math.PI * (ms % (long) (period * 1000)) / (period * 1000)); }
    static int[] ledColours(String m, long ms) { // {left, right} for zone 1; ambient handled by the caller
        double sp = Math.max(1, Math.min(10, num(cfg.getOrDefault("led_speed", "5"), 5)));
        boolean link = !"0".equals(cfg.get("led_link"));
        int c1 = ledHex("led_c1", 0x3F6BFF), c2 = link ? c1 : ledHex("led_c2", c1);
        switch (m) {
            case "breath": { double f = 0.12 + 0.88 * wave(ms, 7 - 0.6 * sp); return new int[]{lscale(c1, f), lscale(c2, f)}; }
            case "rainbow": { double h = ms / 1000.0 * 12 * sp; return new int[]{hsv(h), hsv(link ? h : h + 180)}; }
            case "cycle": { int[] pal = {c1, ledHex("led_c2", c1), ledHex("led_c3", c1), ledHex("led_c4", c1)}; double per = 6.5 - 0.5 * sp, t = ms / 1000.0 / per; int i = (int) t % 4; int c = lmix(pal[i], pal[(i + 1) % 4], Math.min(1, (t - Math.floor(t)) * 2.5)); return new int[]{c, c}; }
            case "temp": { int lim = tempLimit(); double f = (Math.max(cpuT, gpuT) - 40.0) / Math.max(5, lim - 40); int c = hsv(120 * (1 - Math.max(0, Math.min(1, f)))); return new int[]{c, c}; }
            case "battery": { int c = hsv(120 * Math.max(0, Math.min(1, (battPctC - 15) / 70.0))); return new int[]{c, c}; }
            case "fps": { if (sPkg == null || target <= 0) return new int[]{c1, c2}; double f = fps / (double) target; int c = f >= 0.95 ? 0x20FF40 : f >= 0.8 ? 0xFFC000 : 0xFF2010; return new int[]{c, c}; }
            case "pgame": { int c = 0xFFFFFF; try { c = Integer.parseInt(user.getProperty(sPkg + ".led", "ffffff"), 16) & 0xFFFFFF; } catch (Exception e) { } return new int[]{c, c}; } // per-game colour
            default: return new int[]{c1, c2}; // static
        }
    }
    static void ledZone(int k, int zone, int rgb, double bri, int[] last) {
        int r = (int) Math.min(255, (rgb >> 16 & 255) * bri), g = (int) Math.min(255, (rgb >> 8 & 255) * bri), b = (int) Math.min(255, (rgb & 255) * bri);
        int v = r << 16 | g << 8 | b; if (last[0] == v) return; last[0] = v;
        write0(LEDF[k] + "brightness", zone + "-" + r + ":" + g + ":" + b);
    }
    static final int[][] led2W = {{-1}, {-1}};
    static String ledShown() { // what the sticks show now (after brightness): "off", "system" (Odin's picker) or "rrggbb,rrggbb"
        if (ledDark || ledsOff) return "off"; if (!ambOn) return "system";
        StringBuilder r = new StringBuilder(); for (int k = 0; k < 2; k++) { int[] o = ambW[k]; r.append(k > 0 ? "," : "").append(String.format("%02x%02x%02x", Math.max(0, o[0]), Math.max(0, o[1]), Math.max(0, o[2]))); } return r.toString(); }
    static final float[][] ambGame = new float[2][3]; static volatile boolean ambGameOk; static String ambGamePkg; static long gameCapAt;
    static void ambientLoop() {
        long capAt = 0, wroteAt = 0, briAt = 0; double bri = 0.4;
        while (true) try {
            long ms = System.currentTimeMillis();
            if (ms - battAt > 5000) { battAt = ms; battPctC = (int) num(read(BAT + "capacity"), 100); String st = String.valueOf(read(BAT + "status")).trim(); battDis = st.startsWith("Discharging"); battChg = st.startsWith("Charging") || st.startsWith("Full"); }
            boolean show = ctx != null && scrOn && !standby && !ledsOff;
            String m = ledMode(); int warn = -1; double wp = 0; // warning colour and its pulse period
            if (show && on("led_lowbatt") && battDis && battPctC < 15) { warn = 0xFF1A10; wp = 1.4; }
            else if (show && on("led_heat") && Math.max(cpuT, gpuT) >= tempLimit() - 2) { warn = 0xFF7A00; wp = 0.7; }
            else if (show && on("led_charge") && battChg && sPkg == null) { warn = 0x20FF50; wp = 3.2; }
            boolean act = show && (warn >= 0 || !"system".equals(m));
            if (!act) { if (ambOn) { ambOn = false; if (show || !standby && !ledsOff) { if (ledDark) { ledDark = false; ledsEnable(true); } restoreLedColour(); } } Thread.sleep(1000); continue; }
            if (warn < 0 && "off".equals(m)) { if (!ledDark) { for (int k = 0; k < 2; k++) write0(LEDF[k] + "enable", "0"); ledDark = true; } ambOn = true; Thread.sleep(1000); continue; }
            if (ledDark) { for (int k = 0; k < 2; k++) write0(LEDF[k] + "enable", "1"); ledDark = false; for (int k = 0; k < 2; k++) { ambW[k] = new int[]{-1, -1, -1}; led2W[k][0] = -1; } }
            boolean amb = warn < 0 && "ambient".equals(m), anim = warn >= 0 || m.equals("breath") || m.equals("rainbow") || m.equals("cycle");
            Thread.sleep(anim ? 66 : 200); ms = System.currentTimeMillis(); // animations at 15 Hz, the rest at 5 Hz (eased)
            if (ms - briAt > 2000) { briAt = ms; try { bri = Double.parseDouble(getSys(LED)); } catch (Exception e) { } }
            double eb = bri; { String sp = sPkg; long lb = sp != null ? num(user.getProperty(sp + ".ledbri"), -1) : -1; if (lb >= 0) eb = lb / 100.0 * heatDim; } // per-game brightness (the app's setting already carries the heat dim)
            if (amb) eb *= autoK(Math.max(cpuT, gpuT), tempLimit()); // Auto: dimmer as the Thor heats up
            boolean pz = pauseView != null; String gp = sPkg; if (gp == null || !gp.equals(ambGamePkg)) { ambGamePkg = gp; ambGameOk = false; }
            if (amb && pz) { if (ambGameOk) for (int k = 0; k < 2; k++) ambTgt[k] = ambGame[k].clone(); } // paused (Game settings): the pause screen is on top, keep the game's colours (user 2026-12-12: Auto looked broken = grey)
            else if (amb) {
                if (ms - capAt >= (sPkg != null ? 500 : 1000)) { capAt = ms; if (ambSample()) { if (gp != null) { for (int k = 0; k < 2; k++) ambGame[k] = ambTgt[k].clone(); ambGameOk = true; } } else { if (++ambFails >= 3) { log("ambient leds: capture failing, retry in 30 s"); ambFails = 0; Thread.sleep(30000); } continue; } ambFails = 0; }
            } else {
                if (gp != null && !pz && ms - gameCapAt > 2000) { gameCapAt = ms; if (ambSample()) { for (int k = 0; k < 2; k++) ambGame[k] = ambTgt[k].clone(); ambGameOk = true; } } // a fresh game sample, so Auto picked under the pause screen starts right
                int[] c = warn >= 0 ? new int[]{lscale(warn, 0.15 + 0.85 * wave(ms, wp)), 0} : ledColours(m, ms); if (warn >= 0) c[1] = c[0];
                for (int k = 0; k < 2; k++) { ambTgt[k][0] = c[k] >> 16 & 255; ambTgt[k][1] = c[k] >> 8 & 255; ambTgt[k][2] = c[k] & 255; }
            }
            ambOn = true;
            boolean force = ms - wroteAt > 5000; // Odin rewrites its picker colour on its own events
            float ease = anim ? 1f : 0.33f;
            for (int k = 0; k < 2; k++) {
                int[] o = new int[3]; boolean moved = false;
                for (int j = 0; j < 3; j++) { ambCur[k][j] += (ambTgt[k][j] - ambCur[k][j]) * ease; o[j] = (int) Math.min(255, ambCur[k][j] * eb); if (Math.abs(o[j] - ambW[k][j]) >= (anim ? 1 : 2)) moved = true; }
                if (moved || force) { write0(LEDF[k] + "brightness", "1-" + o[0] + ":" + o[1] + ":" + o[2]); ambW[k] = o; }
                // second light (stick base) only when a colour is set for it, in static/breath
                String zk = k == 0 ? "led_c3" : "led_c4"; String zv = cfg.get(zk);
                if (warn < 0 && zv != null && !zv.isEmpty() && !"none".equals(zv) && (m.equals("static") || m.equals("breath"))) { int z = ledHex(zk, 0); if (m.equals("breath")) z = lscale(z, 0.12 + 0.88 * wave(ms, 7 - 0.6 * Math.max(1, Math.min(10, num(cfg.getOrDefault("led_speed", "5"), 5))))); if (force) led2W[k][0] = -1; ledZone(k, 2, z, eb, led2W[k]); }
            }
            if (force) wroteAt = ms;
        } catch (Throwable t) { log("stick lights: " + (t instanceof InvocationTargetException ? t.getCause() : t)); try { Thread.sleep(30000); } catch (InterruptedException e) { } }
    }
    static Object capTok; static Object capArgs;
    static boolean ambSample() throws Exception {
        if (hdrView != null) { int[] px = capture(600); if (px == null) return false; for (int k = 0; k < 2; k++) ambColour(px, CW, CH, k * CW / 2, (k + 1) * CW / 2, ambTgt[k]); return true; }
        int[] px = captureSmall(); if (px == null) return false; // HDR off: a 32x18 frame is plenty for two colours (256x144 made SurfaceFlinger render 32x the pixels)
        for (int k = 0; k < 2; k++) ambColour(px, SW, SH, k * SW / 2, (k + 1) * SW / 2, ambTgt[k]);
        return true;
    }
    // 64x36 pixels of the top screen (what apps draw, before our colour matrix); the HDR mask's darkening is divided back out.
    // Shared by the stick LEDs and HDR: a frame younger than maxAge ms is reused.
    static final int CW = MW * 2, CH = MH * 2; static int[] capPx; static long capAt;
    static final int SW = 32, SH = 18; static Object capArgsS;
    static int capUid = -1, capBlack; static String capBad; static final Map<String, Integer> uids = new HashMap<>();
    static int appUid(String pkg) {
        Integer v = uids.get(pkg); if (v != null) return v; int u = -1;
        try { Object pm = ctx.getClass().getMethod("getPackageManager").invoke(ctx); Object ai = pm.getClass().getMethod("getApplicationInfo", String.class, int.class).invoke(pm, pkg, 0); u = ai.getClass().getField("uid").getInt(ai); } catch (Throwable t) { }
        uids.put(pkg, u); return u;
    }
    static Object capArgsOf(int w, int h) throws Exception { return capArgsOf(w, h, -1); }
    static Object capArgsOf(int w, int h, int uid) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        if (capTok == null) capTok = sc.getMethod("getInternalDisplayToken").invoke(null); // the top (internal) display
        Class<?> b = Class.forName("android.view.SurfaceControl$DisplayCaptureArgs$Builder");
        Object bl = b.getConstructor(Class.forName("android.os.IBinder")).newInstance(capTok);
        b.getMethod("setSize", int.class, int.class).invoke(bl, w, h);
        if (uid > 0) b.getMethod("setUid", long.class).invoke(bl, (long) uid);
        return b.getMethod("build").invoke(bl);
    }
    static int[] shot(Object args, int w, int h) throws Exception {
        Object shot = Class.forName("android.view.SurfaceControl").getMethod("captureDisplay", args.getClass()).invoke(null, args); if (shot == null) return null;
        android.graphics.Bitmap hw = (android.graphics.Bitmap) shot.getClass().getMethod("asBitmap").invoke(shot), bm = hw == null ? null : hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
        try { Object hb = shot.getClass().getMethod("getHardwareBuffer").invoke(shot); hb.getClass().getMethod("close").invoke(hb); } catch (Throwable t) { }
        if (hw != null) hw.recycle(); if (bm == null) return null;
        int[] px = new int[w * h]; bm.getPixels(px, 0, w, 0, 0, w, h); bm.recycle(); return px;
    }
    static synchronized int[] captureSmall() throws Exception { if (capArgsS == null) capArgsS = capArgsOf(SW, SH); return shot(capArgsS, SW, SH); }
    static synchronized int[] capture(long maxAge) throws Exception {
        long now = System.currentTimeMillis(); if (capPx != null && now - capAt <= maxAge) return capPx;
        // only the game's own layers (setUid): no HDR mask, Thor Manager or other overlay in the picture, ~6 ms vs 26 (user 2026-12-12: smudges =
        // the mask divided back out of a frame it no longer matched, fed into the next mask). Black frames (layer owned by another uid) -> whole display
        String gp = sPkg != null ? sPkg : lookPkg; int u = gp == null || gp.equals(capBad) ? -1 : appUid(gp);
        if (u != capUid || capArgs == null) { capUid = u; capArgs = capArgsOf(CW, CH, u); }
        int[] px = shot(capArgs, CW, CH); if (px == null) return null;
        if (capUid > 0) { int mx = 0; for (int k = 0; k < px.length; k += 7) mx = Math.max(mx, px[k] & 0xFFFFFF); if (mx == 0) { if (++capBlack >= 3) { capBad = gp; log("hdr capture: " + gp + " draws in another app's layer, whole display"); } } else capBlack = 0; capPx = px; capAt = now; return px; }
        if (hdrView != null) for (int k = 0; k < px.length; k++) { // undo the HDR mask (2x2 capture pixels per cell)
            float a = hdrA[k / CW / 2 * MW + k % CW / 2]; if (a <= 0.004f) continue; double f = 1 / (1.0 - a);
            px[k] = 0xFF000000 | (int) Math.min(255, (px[k] >> 16 & 255) * f) << 16 | (int) Math.min(255, (px[k] >> 8 & 255) * f) << 8 | (int) Math.min(255, (px[k] & 255) * f);
        }
        capPx = px; capAt = now; return px;
    }
    // vivid pixels win (weight sat^2 x value), shown at full saturation, blended smoothly toward white as the half gets greyer (the old
    // hard colour/white switch flickered on mixed scenes); level never below 40 % (dark games left the sticks almost off)
    static void ambColour(int[] px, int pw, int ph, int x0, int x1, float[] out) {
        double r = 0, g = 0, b = 0, w = 0, v = 0; int n = 0;
        for (int y = 0; y < ph; y++) for (int x = x0; x < x1; x++) {
            int c = px[y * pw + x], cr = c >> 16 & 255, cg = c >> 8 & 255, cb = c & 255, mx = Math.max(cr, Math.max(cg, cb)), mn = Math.min(cr, Math.min(cg, cb));
            double sat = mx == 0 ? 0 : (mx - mn) / (double) mx, k = sat * sat * mx / 255.0;
            r += cr * k; g += cg * k; b += cb * k; w += k; v += mx / 255.0; n++;
        }
        double lvl = 0.4 + 0.6 * Math.sqrt(Math.min(1, v / n * 1.4)), mix = Math.max(0, Math.min(1, (w / n - 0.02) / 0.1)), m = Math.max(r, Math.max(g, b));
        double[] col = m > 0 ? new double[]{r / m, g / m, b / m} : new double[]{1, 1, 1};
        for (int j = 0; j < 3; j++) out[j] = (float) ((col[j] * mix + 0.85 * (1 - mix)) * 255 * lvl);
    }
    static void restoreLedColour() { // Odin's picker colour back (what its tile set)
        try {
            String[] cols = String.valueOf(getSys("joystick_led_light_picker_color")).split(","); double bri = Double.parseDouble(getSys(LED));
            for (int k = 0; k < 2 && k < cols.length; k++) {
                long c = Long.parseLong(cols[k].trim().replace("#", ""), 16);
                write0(LEDF[k] + "brightness", "1-" + (int) ((c >> 16 & 255) * bri) + ":" + (int) ((c >> 8 & 255) * bri) + ":" + (int) ((c & 255) * bri));
                ambW[k] = new int[]{-1, -1, -1};
            }
        } catch (Throwable t) { log("leds restore: " + t); }
    }
    static volatile boolean ledsWish = true; static final Object ledsLock = new Object();
    static void ledsWant(boolean on) { ledsWish = on; if (!on || ledsOff) new Thread(() -> { synchronized (ledsLock) { boolean w = ledsWish; if (w == ledsOff) ledsEnable(w); } }, "leds").start(); } // standby on/off threads can run out of order: apply the latest
    static void ledsEnable(boolean onNow) { // standby: sticks dark; wake: your joystick_light_enabled back
        String[] en = String.valueOf(getSys("joystick_light_enabled")).split(",");
        for (int k = 0; k < 2; k++) write0(LEDF[k] + "enable", onNow ? (k < en.length ? en[k].trim() : "1") : "0");
        ledsOff = !onNow; if (onNow) { ledDark = false; for (int k = 0; k < 2; k++) { ambW[k] = new int[]{-1, -1, -1}; led2W[k][0] = -1; } } /* light engine re-applies "off" mode and rewrites the colour at once (the enable toggle can reset it) */
    }
    /** What Android wants on the bottom panel now (its own brightness for that display, through the panel's curve), -1 = unknown. The panel itself can't be asked:
     *  after a restart during heat it still held our dimmed value, which then passed for your brightness and stayed (24% light, 2026-12-26). */
    static long botSys = -1, botSysAt, botOffAt;
    static long botAndroid() {
        if (testing || quiet || ctx == null) return -1; long n = System.currentTimeMillis(); if (n - botSysAt < 1000 && botSysAt > 0) return botSys; botSysAt = n; botSys = -1;
        try { int id = bottomDisplay(); if (id < 0) return -1; Object dm = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "display"); float f = Float.NaN;
            try { Object d = dm.getClass().getMethod("getDisplay", int.class).invoke(dm, id), bi = d.getClass().getMethod("getBrightnessInfo").invoke(d); f = bi.getClass().getField("adjustedBrightness").getFloat(bi); } catch (Throwable t) { } // with Android's own dimming before the screen goes off
            if (!(f > 0 && f <= 1)) f = (Float) dm.getClass().getMethod("getBrightness", int.class).invoke(dm, id);
            if (f > 0 && f <= 1) botSys = toRaw(f * 255); } catch (Throwable t) { }
        return botSys; }
    static boolean botWrong(long cur, long sys) { return sys > 0 && Math.abs(cur - sys) > 8 + sys * 0.03; }
    static synchronized void dimPanel(int i, String path) { // tick (heat) and the HDR thread (12 Hz)
        String key = i == 0 ? "bl0" : "blh1";
        long cur = num(read(path), -1); if (cur <= 0) return;
        // bottom at Thor Manager's own dim level: that's its brightness, leave it (it restores bl1 itself)
        if (i == 1 && (cur == BL_LOW || dash != null && dash.dim)) return; // our last write is kept: Thor Manager puts that value back, so it still reads as ours
        long bw = i == 1 ? botRaw(1) : -1, sys = i == 1 && bw < 0 ? botAndroid() : -1; boolean unforce = i == 1 && bw < 0 && botPre > 0; // bottom slider set (or joined) / just cleared
        if (bw > 0) { if (botPre < 0) botPre = blW[1] < 0 ? cur : blB[1]; blB[1] = bw; } // the bottom slider is the base; the brightness from before is kept for later
        else if (unforce) { blB[1] = sys > 0 ? sys : botPre; botPre = -1; }
        else if (blW[i] < 0 || cur != blW[i]) blB[i] = sys > 0 ? sys : cur; // not our value: the brightness you (or auto brightness) set
        double gain = heatDim * autoDim() * (i == 0 ? hdrRho : 1); // top panel: HDR headroom on top of your brightness (HDR ramps out when hot)
        if (Math.abs(gain - 1) > 0.002 || bw > 0) {
            if (blW[i] < 0 && bw < 0) { state.setProperty(key, String.valueOf(blB[i])); save(state, D + "/gov.state"); }
            long want = bw > 0 ? botRaw(gain) : Math.min(4095, Math.max(i == 1 ? Math.min(blB[i], BL_LOW + 1) : 1, Math.round(blB[i] * gain)));
            if (cur != want) write(path, want);
            blW[i] = want; if (i == 0) hdrEff = hdrRho != 1 ? want / (blB[i] * heatDim * autoDim()) : 1;
        } else if (blW[i] >= 0 || unforce) { // cooled / boost off / bottom slider cleared: back to the brightness it had
            write(path, blB[i]); blW[i] = -1; state.remove(key); save(state, D + "/gov.state"); if (i == 0) hdrEff = 1;
        } else if (i == 0) hdrEff = 1;
        else if (!botWrong(cur, sys)) botOffAt = 0; // nothing dimmed: the panel must show Android's brightness
        else if (botOffAt == 0) botOffAt = System.currentTimeMillis();
        else if (System.currentTimeMillis() - botOffAt > 3000) { botOffAt = 0; write(path, sys); log("bottom screen was stuck at " + cur + " of 4095: back to your brightness, " + sys); }
    }


    // ================= Banners (user 2026-12-12): small notifications that drop in from the top of the top screen and leave by
    // themselves. Not touchable, never focused, hardware drawn (composited by the display: no fps cost), one at a time, queued.
    // banner(title, text, kind): kind 0 = info (accent), 1 = tip (gold), 2 = warning (red; waits out standby, tips are dropped there).
    static final ArrayDeque<String[]> banQ = new ArrayDeque<>(); static boolean banBusy; static final HashMap<String, Long> banSeen = new HashMap<>();
    static void banner(String title, String text, int kind) { banner(title, text, kind, null); }
    // page: a Thor Tuner app page a tap on the banner opens (v5.6 drain warning -> Battery); touchable only while no game runs
    static void banner(String title, String text, int kind, String page) {
        if (ui == null || ctx == null || testing) return;
        long n = System.currentTimeMillis(); String k = title + "|" + text;
        synchronized (banQ) { Long t = banSeen.get(k); if (t != null && n - t < 30000) return; banSeen.put(k, n); if (banSeen.size() > 64) banSeen.clear(); if (banQ.size() >= 4) banQ.pollFirst(); banQ.add(new String[]{title, text == null ? "" : text, String.valueOf(kind), page}); }
        log("banner: " + title + (text == null || text.isEmpty() ? "" : " | " + text)); ui.post(ThorGov::banNext);
    }
    static void banNext() { // UI thread
        if (banBusy) return; String[] b; synchronized (banQ) { b = banQ.poll(); } if (b == null) return;
        if (!sbWins.isEmpty() || standby || !scrOn) { if ("2".equals(b[2])) { synchronized (banQ) { banQ.addFirst(b); } ui.postDelayed(ThorGov::banNext, 3000); } else ui.post(ThorGov::banNext); return; }
        try {
            fonts(); Object[] dw = displayWin(0); final WindowManager wm = (WindowManager) dw[1]; int W = (Integer) dw[2];
            final Banner v = new Banner((android.content.Context) dw[0], b[0], b[1], (int) num(b[2], 0), W - 120);
            final boolean tap = b[3] != null && sPkg == null; // a tap action, and no game that could lose the touch
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(v.w, Banner.H, 2015, 8 | (tap ? 0 : 16) | 256 | 512, -3); // not focusable, not touchable: games never notice it
            if (tap) { final String pg = b[3]; v.setOnTouchListener((vv, e) -> { if (e.getActionMasked() == 1) { haptic(0); openApp(pg); try { vv.setVisibility(8); } catch (Throwable t) { } } return true; }); }
            lp.gravity = 48 | 1; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerBanner"); hwAccel(lp);
            wm.addView(v, lp); banBusy = true;
            v.play("2".equals(b[2]) ? 5200 : b[1].length() > 50 ? 4800 : 3600, () -> { try { wm.removeView(v); } catch (Throwable t) { } banBusy = false; ui.postDelayed(ThorGov::banNext, 350); });
        } catch (Throwable t) { banBusy = false; log("banner: " + t); }
    }
    static class Banner extends View {
        static final int H = 120, PH = 88, TOP = 18; // window, pill height, gap from the screen edge
        final String title, text; final int kind, w; float k; // k = how far in (0..1)
        final android.graphics.Paint p = new android.graphics.Paint(1); final android.graphics.Typeface tb = font("InterVariable.ttf", 650), tr = font("InterVariable.ttf", 450);
        String t1, t2; android.graphics.Shader fill, glow, edge;
        Banner(android.content.Context c, String title, String text, int kind, int max) {
            super(c); this.title = title; this.text = text; this.kind = kind;
            float iw = 96; t1 = cut(title, tb, 27, max - iw - 36); t2 = cut(text, tr, 23, max - iw - 36);
            p.setTypeface(tb); p.setTextSize(27); float a = p.measureText(t1); p.setTypeface(tr); p.setTextSize(23); float bw = t2.isEmpty() ? 0 : p.measureText(t2);
            w = (int) Math.min(max, iw + Math.max(a, bw) + 40);
        }
        String cut(String t, android.graphics.Typeface tf, float sz, float max) { if (t == null) return ""; p.setTypeface(tf); p.setTextSize(sz); if (p.measureText(t) <= max) return t; while (t.length() > 1 && p.measureText(t + "…") > max) t = t.substring(0, t.length() - 1); return t.trim() + "…"; }
        void play(long hold, Runnable done) {
            android.animation.ValueAnimator in = android.animation.ValueAnimator.ofFloat(0, 1); in.setDuration(PauseView.real(320));
            in.setInterpolator(new android.view.animation.DecelerateInterpolator(2f)); in.addUpdateListener(a -> { k = (Float) a.getAnimatedValue(); invalidate(); }); in.start();
            ui.postDelayed(() -> { android.animation.ValueAnimator out = android.animation.ValueAnimator.ofFloat(k, 0); out.setDuration(PauseView.real(260));
                out.setInterpolator(new android.view.animation.AccelerateInterpolator(1.6f)); out.addUpdateListener(a -> { k = (Float) a.getAnimatedValue(); invalidate(); }); out.start();
                ui.postDelayed(done, PauseView.real(260) + 40); }, PauseView.real(320) + hold);
        }
        @Override protected void onDraw(android.graphics.Canvas c) {
            float y = TOP - (1 - k) * (PH + TOP + 8), r = PH / 2f; int acc = kind == 2 ? Dash.HOT : kind == 1 ? Dash.ORANGE : Dash.ACC == 0xFFFFFFFF ? Dash.OK : Dash.ACC;
            c.save(); c.translate(0, y); p.setAlpha(255);
            if (fill == null) { boolean h = kind == 2; // made once per banner
                fill = new android.graphics.LinearGradient(0, 0, 0, PH, h ? 0xF8301412 : 0xF81C1C1F, h ? 0xF81E0C0A : 0xF80E0E0F, android.graphics.Shader.TileMode.CLAMP);
                glow = new android.graphics.RadialGradient(48, PH / 2f, 170, new int[]{0x4C000000 | acc & 0xFFFFFF, acc & 0xFFFFFF}, null, android.graphics.Shader.TileMode.CLAMP);
                edge = new android.graphics.LinearGradient(0, 0, 0, PH * 0.6f, 0x38FFFFFF, 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP); }
            p.setStyle(android.graphics.Paint.Style.FILL); p.setColor(0xFF000000);
            p.setShader(fill); c.drawRoundRect(2, 0, w - 2, PH, r, r, p); p.setShader(glow); c.drawRoundRect(2, 0, w - 2, PH, r, r, p);
            p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(2); p.setShader(edge); c.drawRoundRect(3, 1, w - 3, PH - 1, r, r, p); p.setShader(null);
            float ik = Math.min(1, k * 1.25f); p.setStyle(android.graphics.Paint.Style.FILL); p.setColor(acc); c.drawCircle(48, PH / 2f, 22 * (0.6f + 0.4f * ik), p);
            p.setColor(kind == 0 ? 0xFF000000 : kind == 1 ? 0xFF000000 : 0xFFFFFFFF); p.setTypeface(tb); p.setTextSize(28); String g = kind == 2 ? "!" : kind == 1 ? "i" : "✓"; c.drawText(g, 48 - p.measureText(g) / 2, PH / 2f + 10, p);
            boolean two = !t2.isEmpty(); p.setColor(0xFFFFFFFF); p.setTypeface(tb); p.setTextSize(27); c.drawText(t1, 96, two ? 38 : PH / 2f + 10, p);
            if (two) { p.setColor(kind == 2 ? 0xFFFFB4AE : 0xFFA1A1A8); p.setTypeface(tr); p.setTextSize(23); c.drawText(t2, 96, 70, p); }
            c.restore();
        }
    }
    // a random tip while a game loads (never the same one twice in a row)
    static final String[] TIPS = {
        "Press the AYN button for Thor Manager: every game's settings live there",
        "Every setting saves per game: Hz, clocks, filters, lights, brightness, sound",
        "Frame generation can double a game's FPS: Thor Manager > Performance",
        "Try a screen filter: CRT, LCD grid, Game Boy and more in Thor Manager > Display",
        "Give each game its own stick light colour: Thor Manager > Lights",
        "Join the brightness sliders to set both screens at once: Thor Manager > Display",
        "Auto brightness dims both screens as the Thor heats up: Thor Manager > Display",
        "Pause any game from Thor Manager: it freezes, so heat and battery drain stop",
        "Instant replay keeps the last 20 s: turn it on in Thor Manager > Capture",
        "Own Lossless Scaling? Pick Lossless.dll in the Thor Tuner app > Performance",
        "Cap a game at 30 or 40 fps to save battery: Thor Manager > Performance",
        "Set the frame rate to 60 or 120 Hz per game in Thor Manager > Performance",
        "Each game can have its own fan speed and power limit: Thor Manager > Power",
        "Standby kicks in after 15 s idle: lowest clocks, muted, any button wakes it",
        "Like Thor Tuner? Star it on GitHub so more Thor owners can find it"};
    static int tipLast = -1; static String banTop; static String appliedPkg; static long appliedAt;
    static String tip() { int i; do { i = (int) (Math.random() * TIPS.length); } while (i == tipLast && TIPS.length > 1); tipLast = i; return TIPS[i]; }
    static void loadBanner(String pkg) { int hz = hzOf(keyOf(pkg), pkg); String m = hzSrc(keyOf(pkg), pkg); banner("Loading " + nameOf(pkg), (("set".equals(m) || "cap".equals(m) || "forced".equals(m)) ? hz + " Hz · " : "") + "Tip: " + tip(), 1); }
    // what was put in place for this game, one line
    static String applied(String pkg) {
        List<String> a = new ArrayList<>();
        a.add(curHz + " Hz" + ("auto".equals(hzMode) ? " (Auto)" : ""));
        String fg = gget(pkg, "fg", "off"), cd = "/data/data/" + pkg + "/cache/"; if (!"off".equals(fg) && fgWhy(pkg) == null && !new File(cd + "angle_failed").exists() && !new File(cd + "zerofg_failed").exists()) a.add(fg + "x frame gen"); // crashed before = skipped
        a.add(sysFor(pkg) ? "AYN clocks" : "max".equals(cpuMode(pkg)) ? "CPU Max" : "cool".equals(cpuMode(pkg)) ? "CPU Cool" : "Auto clocks");
        String f = fltOf(pkg); int fi = f == null ? -1 : Arrays.asList(FN).indexOf(f); if (fi > 0) a.add(FL[fi] + " filter");
        String h = user.getProperty(pkg + ".hdr"); int hi = h == null ? -1 : Arrays.asList(HDRU).indexOf(h); if (hi > 0) a.add("HDR " + HDRUL[hi]);
        String l = user.getProperty(pkg + ".led"); if (l != null) a.add("auto".equals(l) ? "lights Auto" : "dark".equals(l) ? "lights off" : "own light colour");
        if (user.getProperty(pkg + ".bri") != null || user.getProperty(pkg + ".bbri") != null) a.add("brightness");
        if (sessCap > 0) a.add(sessCap + " fps cap"); if (tdpOf(pkg) > 0) a.add(String.format("%.1f W limit", tdpOf(pkg)));
        return String.join(" · ", a);
    }
    // red warnings (checked every 5 s): battery 15/10/5 %, RAM nearly full, too hot (clocks being cut), getting hot
    static long wChkAt, wRamAt, wHotAt, wWarmAt; static int wBattLvl = 100; static boolean wWarmArmed = true;
    static void warnTick(long ms, int limit) {
        if (ms - wChkAt < 5000) return; wChkAt = ms;
        int pct = (int) num(read(BAT + "capacity"), 100); String st = String.valueOf(read(BAT + "status")).trim();
        if (!st.startsWith("Discharging")) wBattLvl = 100;
        else for (int lv : new int[]{5, 10, 15}) if (pct <= lv && wBattLvl > lv) { wBattLvl = lv; banner("Battery low: " + pct + "%", lv <= 5 ? "Plug in now: the Thor will turn off soon" : "Plug in soon" + (ms - lastLeftAt < 600000 ? lastLeft : ""), 2); break; }
        long[] mi = memInfo(); if (mi[0] > 0 && mi[1] * 100 / mi[0] < 7 && ms - wRamAt > 180000) { wRamAt = ms; banner("RAM is running out", (mi[1] / 1024) + " MB left: close apps you aren't using", 2); }
        if (temp >= limit - 2) { if (ms - wHotAt > 180000) { wHotAt = ms; banner("Thor is overheating: " + temp + "°C", "Clocks and brightness are coming down to cool it", 2); } }
        else if (temp >= limit - 6 && wWarmArmed && ms - wWarmAt > 300000) { wWarmAt = ms; wWarmArmed = false; banner("Temperature high: " + temp + "°C", "The fan is on full. A lower frame rate or power limit helps", 2); }
        if (temp < limit - 9) wWarmArmed = true;
    }

    // ================= Thor Manager extras (user 2026-12-11): all optional, per game, off by default =================
    static final java.util.concurrent.ConcurrentLinkedQueue<String[]> reqQ = new java.util.concurrent.ConcurrentLinkedQueue<>(); // {pkg, key, value} from taps
    static volatile boolean reqShot, clipSave, paused, pauseBusy;
    static int reqTdpLog;
    static void gset(String pkg, String k, String v) {
        String key = "replay".equals(k) || "shotbot".equals(k) || pkg == null ? k : pkg + "." + k; // no game: the setting for outside games (Join / Auto brightness)
        if (v == null || v.isEmpty() || "off".equals(v) && !"replay".equals(k)) user.remove(key); else user.setProperty(key, v);
        save(user, D + "/gov_user.prop");
        boolean live = pkg != null && pkg.equals(sPkg); String n = pkg == null ? "" : appName(pkg) + ": ", sv = " (saved for this game)";
        switch (k) {
            case "fps": overlay(pkg); changedAt = System.currentTimeMillis(); log(pkg + " fps cap " + v); note(n + ("off".equals(v) ? "no FPS cap" : v + " fps cap") + ", restart the game to apply"); break;
            case "tdp": if (!"off".equals(v) && reqTdpLog++ % 8 != 0) break; log(pkg + " power limit " + v); note(n + ("off".equals(v) ? "no power limit" : "power limit " + v + " W") + sv); break;
            case "pad": if (live) { padSet = -2; pad(vis[0]); } note(n + ("xbox".equals(v) ? "Xbox/PS5 buttons" : "nintendo".equals(v) ? "Nintendo buttons" : "button layout Auto") + sv); break;
            case "turbo": if (live) gyroSync(); note(n + (v == null || v.isEmpty() ? "turbo off" : "turbo on " + v.replace(",", ", ")) + sv); break;
            case "gyro": case "gyrol2": if (live) gyroSync(); note(n + "gyro aim " + gget(pkg, "gyro", "off") + ("1".equals(gget(pkg, "gyrol2", "0")) ? ", only while L2 is held" : "") + sv); break;
            case "xhair": if (live) xhairSync(); note(n + "crosshair " + (v == null ? "off" : v) + sv); break;
            case "audio": if (live) audioPreset(pkg); note(n + "speaker sound " + (v == null ? "standard" : v) + sv); break;
            case "hdr": if (live) hdrOn = hdrOf(pkg); break; // tt_gset tests; Thor Manager taps use reqHdr
            case "brij": note(n + ("1".equals(v) ? "one slider for both screens" : "screens set separately") + (pkg != null ? sv : "")); dimPanel(1, BL1); break;
            case "bria": note(n + ("1".equals(v) ? "Auto brightness: both screens dim as the Thor heats up" : "Auto brightness off") + (pkg != null ? sv : "")); break;
            case "led": note(n + "stick lights " + (v == null ? "as the app sets them" : "auto".equals(v) ? "Auto (screen colours)" : "dark".equals(v) ? "off" : "#" + v) + sv); break;
            case "ledbri": if (v == null || reqTdpLog++ % 8 == 0) note(n + "stick brightness " + (v == null ? "as the app sets it" : v + "%") + sv); break;
            case "perf": if ("system".equals(v)) note(n + "AYN's own clocks (Odin High)" + sv); else { changedAt = System.currentTimeMillis(); } break;
            case "cpu": case "gpu": changedAt = System.currentTimeMillis(); markDirty(); log(pkg + " " + k + "=" + (v == null ? "auto" : v));
                if (!"system".equals(user.getProperty(pkg + ".perf"))) note(n + k.toUpperCase() + " " + (v == null || "off".equals(v) ? (EMU.matcher(pkg).find() ? "Auto: lowest clocks that keep the emulator at full speed" : "Auto: lowest clocks that stay smooth") : "cool".equals(v) ? "Cool: capped at 65%" : "Max: full speed") + sv); break;
            case "fg": case "fgq": case "fge": { String f = gget(pkg, "fg", "off"), bk = baseKey(pkg), hz = "";
                if ("fge".equals(k) || "fg".equals(k)) { new File("/data/data/" + pkg + "/cache/zerofg_failed").delete(); new File("/data/data/" + pkg + "/cache/angle_failed").delete(); } // a new choice = try again
                if ("fg".equals(k)) { // the screen follows: game fps x multiplier. Off = Hz back to Auto
                    if ("off".equals(f)) { user.setProperty(bk + ".hz", "auto"); save(user, D + "/gov_user.prop"); hz = ", Hz back to Auto"; }
                    else { String fk = fgKey(pkg); if (fgAuto(fk)) fgSetHz(pkg, "auto"); else { user.remove(pkg + ".fps"); save(user, D + "/gov_user.prop"); }
                        int b = fgBase(pkg), m = (int) num(f, 2), h = (int) num(hzPref(fk), 120); hz = ", " + h + " Hz" + (b > 0 ? " (game " + b + " fps, " + Math.min(h, b * m) + " fps out)" : ""); } }
                new Thread(() -> emuHz(pkg), "emuhz").start();
                String e = fgEngine(pkg); note(n + ("off".equals(f) ? "frame generation off" : "frame generation " + f + "x with " + ("zerofg".equals(e) ? "ZeroFG" : "Lossless Scaling") + ", " + new String[]{"Max", "Balanced", "Eco"}[Math.max(0, Arrays.asList(FGQ).indexOf(gget(pkg, "fgq", "max")))]) + hz + ": restart the game to apply"); break; }
            case "fghz": user.remove(pkg + ".fghz"); fgSetHz(pkg, v); new Thread(() -> emuHz(pkg), "emuhz").start(); { int h = (int) num(hzPref(fgKey(pkg)), 120), b = fgBase(pkg), m = (int) num(gget(pkg, "fg", "2"), 2);
                note(n + "frame generation at " + h + " Hz" + (b > 0 ? ": game " + b + " fps, " + Math.min(h, b * m) + " fps out" : "") + ("auto".equals(v) ? " (Auto)" : "")); } break;
            case "park": markDirty(); note(n + (v == null || "off".equals(v) ? "cores Auto: spare cores rest" : "all cores on") + sv); break;
            case "mem": note(n + (v == null || "off".equals(v) ? "memory Auto: other apps held back while you play" : "background apps run freely") + sv); break;
            case "replay": note("on".equals(v) ? "Instant replay on: Save clip keeps the last 20-40 s" : "Instant replay off"); break;
            case "shotbot": note("top".equals(v) ? "Screenshots take the top screen" : "Screenshots take both screens (top above bottom)"); break;
        }
    }
    static String gget(String pkg, String k, String def) { return pkg == null ? def : user.getProperty(pkg + "." + k, def); }

    // ---- FPS cap (Android GameManager frame-rate override, read at launch). 40 needs 120 Hz (hzSrc "cap"); the governor's target follows it
    static final String[] FPSV = {"off", "30", "40", "60"};
    static int sessCap; // the cap the running game was started with
    static int fpsCapOf(String pkg) { return (int) num(gget(pkg, "fps", "off"), 0); }
    static int capT(int hz) { return sessCap > 0 ? Math.min(hz, sessCap) : hz; }

    // ---- Power limit (TDP, whole device as Thor Manager shows it). Off by default. Only adds ceilings (Dom.pceil) on top of the
    // governor: it still picks the lowest clocks that hold fps below them; heat ceilings, floors and core parking are untouched.
    // Over the limit (4%): the most power-hungry busy domain loses a step every 0.75 s; under it by 10%: the most held one gets a
    // step back every 1.5 s. Never below a third of a domain's range. Charging: battery current isn't the device's draw, so it holds.
    static final String BAT = "/sys/class/power_supply/battery/";
    static double pwrEma = -1; static long tdpAt; static boolean tdpOnNow;
    static int pwrZero; // ticks (0.25 s) on battery with current_now = 0: a gauge that reports nothing (seen on this unit), so the limit has no input
    static double powerNow() { String st = read(BAT + "status"); if (st == null || !st.trim().startsWith("Discharging")) return -1; return Math.abs(num(read(BAT + "current_now"), 0)) * (double) num(read(BAT + "voltage_now"), 0) / 1e12; }
    static double tdpOf(String pkg) { try { return Math.max(0, Math.min(20, Double.parseDouble(gget(pkg, "tdp", "0")))); } catch (Exception e) { return 0; } }
    static double tdpWeight(Dom d) { return d.gpu ? 1.3 : d.name.equals("cpu7") ? 1.2 : d.name.equals("cpu3") ? 1.0 : 0.5; }
    static void tdpStep(long ms, double p) {
        double w = sPkg == null || sysClocks() || paused ? 0 : tdpOf(sPkg);
        if (p > 0) pwrEma = pwrEma < 0 ? p : pwrEma + (p - pwrEma) * 0.25;
        if (w <= 0) { if (tdpOnNow) { for (Dom d : doms) d.pceil = 999; tdpOnNow = false; markDirty(); } return; }
        if (!tdpOnNow) { for (Dom d : doms) d.pceil = d.top; tdpOnNow = true; }
        if (boosting()) return; // loading at full clocks: the power limit starts once loaded
        if (p <= 0 || pwrEma < 0) return;
        Dom pick = null; double best = -1;
        if (pwrEma > w * 1.04 && ms - tdpAt >= 750) {
            for (Dom d : doms) { int c = Math.min(d.pceil, d.effCap()); if (c <= d.top / 3) continue; double v = tdpWeight(d) * c / d.top * (0.5 + d.util); if (v > best) { best = v; pick = d; } }
            if (pick != null) { pick.pceil = Math.min(pick.pceil, pick.effCap()) - 1; pick.cap = Math.min(pick.cap, pick.pceil); tdpAt = ms; markDirty(); }
        } else if (pwrEma < w * 0.9 && ms - tdpAt >= 1500) {
            for (Dom d : doms) { if (d.pceil >= d.top) continue; double v = 1 - d.pceil / (double) d.top + d.util; if (v > best) { best = v; pick = d; } }
            if (pick != null) { pick.pceil++; tdpAt = ms; markDirty(); }
        }
    }

    // ---- Pause: a focusable dim screen over the game takes the input first (a frozen app that is sent input would ANR), then the
    // game's processes get SIGSTOP. Resume: SIGCONT, then the screen goes. Thor Manager's Resume, Start on the pad, or the game ending.
    static volatile View pauseView; static WindowManager pauseWm; static String pausedPids = ""; static volatile boolean autoPause; // autoPause: paused by opening Game settings
    // Pause (v5.0 rework, user 2026-12-11 "unreliable"): every caller only says what it wants (requestPause); one worker thread moves
    // the game to the latest wish. Before: one request slot read once a second, dropped while a pause/resume ran, so leaving Game
    // settings mid-pause left the game frozen and quick taps were lost. Every change logs why.
    static volatile boolean wantPause; static volatile String pauseWhy = ""; static final Object pauseLock = new Object(); static Thread pauseWorker;
    static void requestPause(boolean on, String why) {
        if (on && sPkg == null) return;
        if (!on) { Runnable gc = galTopClose; if (gc != null && ui != null) ui.post(gc); } // the game comes back: a gallery picture on the top screen must not cover it (v5.6)
        synchronized (pauseLock) { wantPause = on; pauseWhy = why;
            if (pauseWorker == null) { pauseWorker = new Thread(ThorGov::pauseLoop, "pause"); pauseWorker.setDaemon(true); pauseWorker.start(); }
            pauseLock.notifyAll(); }
        Dash d = dash; if (d != null) d.kick();
    }
    static void pauseLoop() {
        while (true) try {
            boolean w; String why;
            boolean guard = false; // outside pauseLock: requestPause (UI thread) takes it, and the guard can take up to 2 s
            synchronized (pauseLock) { while (wantPause == paused) { if (!paused) pauseLock.wait(); else { pauseLock.wait(1000); if (wantPause == paused) { guard = true; break; } } } w = wantPause; why = pauseWhy; }
            if (guard) { pauseGuard(); continue; }
            pauseBusy = true; Dash d = dash; if (d != null) d.kick();
            try { log((w ? "pause: " : "resume: ") + why); pauseGame(w); } finally { pauseBusy = false; }
            synchronized (pauseLock) { if (paused != w && wantPause == w) wantPause = paused; } // couldn't (no game, window refused): stop retrying
            d = dash; if (d != null) d.kick();
        } catch (Throwable t) { log("pause worker: " + t); try { Thread.sleep(500); } catch (InterruptedException e) { } }
    }
    static String pidsOf(String pkg) { // from /proc directly: `ps -A` through a shell took seconds on a busy Thor while the game ran on behind the pause screen
        StringBuilder b = new StringBuilder(); File[] ps = new File("/proc").listFiles();
        if (ps != null) for (File p : ps) { String n = p.getName(); if (n.isEmpty() || !Character.isDigit(n.charAt(0))) continue;
            String c = read(p + "/cmdline"); if (c == null) continue; int z = c.indexOf('\0'); if (z >= 0) c = c.substring(0, z); c = c.trim();
            if (c.equals(pkg) || c.startsWith(pkg + ":")) b.append(n).append(' '); }
        return b.toString().trim();
    }
    static void signal(String pids, int sig) { // SIGSTOP 19 / SIGCONT 18 straight from this (root) process; the shell only if that fails
        boolean ok = true; for (String x : pids.split(" ")) try { Class.forName("android.os.Process").getMethod("sendSignal", int.class, int.class).invoke(null, Integer.parseInt(x), sig); } catch (Throwable t) { ok = false; }
        if (!ok) sh("kill -" + (sig == 19 ? "STOP " : "CONT ") + pids); }
    static void pauseGame(boolean on) { synchronized (pauseGameLock) { pauseGame0(on); } }
    static void pauseGame0(boolean on) {
        if (on == paused) return;
        if (on) {
            String pkg = sPkg; if (pkg == null) return;
            sbFreeze(null, false); // a standby hold first lets go: frozen, the game couldn't answer the focus change the pause screen causes (ANR)
            java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
            final long t0 = System.currentTimeMillis(); ui.post(() -> { long q = System.currentTimeMillis() - t0; pauseWindow(true); log("pause screen: queued " + q + " ms, shown after " + (System.currentTimeMillis() - t0) + " ms"); l.countDown(); });
            boolean up = false; try { up = l.await(6, java.util.concurrent.TimeUnit.SECONDS); Thread.sleep(250); } catch (InterruptedException e) { } // the game handles its focus-lost event first
            // the window add can wait seconds while a heavy game (Roblox) handles losing focus: 2 s gave up, the game ran on and the screen came up late
            if (!up || pauseView == null) { log("pause: the pause screen didn't open in " + (up ? "time" : "6 s") + ", not paused"); ui.post(() -> pauseWindow(false)); note("Couldn't pause " + nameOf(pkg)); return; }
            long w0 = System.currentTimeMillis(); while (inputPending(pkg) && System.currentTimeMillis() - w0 < 4000) try { Thread.sleep(50); } catch (InterruptedException e) { } // frozen with a focus event unanswered = Android's "isn't responding" 5 s later
            long wq = System.currentTimeMillis() - w0; if (wq > 100) log("pause: waited " + wq + " ms for " + appName(pkg) + " to take its focus change");
            pausedPids = pidsOf(pkg); if (!pausedPids.isEmpty()) { state.setProperty("paused", pausedPids); save(state, D + "/gov.state"); audBefore = audTracks(sh("dumpsys media.audio_flinger"), pausedPids, false).keySet(); audHold(pausedPids); signal(pausedPids, 19); }
            paused = true; log(pkg + " paused (" + pausedPids + ")"); if (!autoPause) note(nameOf(pkg) + " paused");
        } else {
            govQuietUntil = System.currentTimeMillis() + 3000; if (!pausedPids.isEmpty()) { signal(pausedPids, 18); audRelease(); audCheck(sPkg, pausedPids); } pausedPids = ""; state.remove("paused"); save(state, D + "/gov.state");
            paused = false; autoPause = false; synchronized (pauseLock) { if (!wantPause) pauseLock.notifyAll(); }
            ui.post(() -> pauseWindow(false)); log("resumed " + sPkg); if (sPkg != null) note(nameOf(sPkg) + " resumed");
        }
    }
    // Android ANRs a window that leaves any input event (a focus change included) unanswered for 5 s, frozen or not. True while the
    // game has events queued or waiting on any of its windows (dumpsys input ~80 ms)
    static boolean inputPending(String pkg) {
        String d = sh("dumpsys input"); int cut = d.indexOf("State at time of last ANR"); if (cut > 0) d = d.substring(0, cut); // the stale copy kept the last ANR's queue forever
        String[] l = d.split("\n");
        for (int i = 0; i + 2 < l.length; i++) { String x = l[i]; if (!x.contains("channelName='") || x.contains("Not Responding") || !(x.contains(" " + pkg + "/") || x.contains(" " + pkg + " (server)'"))) continue; // its activity windows and its own windows (bottom-screen presentation); not Android's ANR dialog about it
            if (!l[i + 1].contains("<empty>") || !l[i + 2].contains("<empty>")) return true; }
        return false;
    }
    // while paused (pause worker, ~1 s): something sent the frozen game an event (focus moved, a touch on its bottom-screen window):
    // thaw it just long enough to answer, then freeze it again, so Android never shows "isn't responding"
    static void pauseGuard() {
        synchronized (pauseGameLock) { String pkg = sPkg, pids = pausedPids; if (!paused || pkg == null || pids.isEmpty() || !inputPending(pkg)) return;
            long t0 = System.currentTimeMillis(); signal(pids, 18);
            while (inputPending(pkg) && System.currentTimeMillis() - t0 < 2000) try { Thread.sleep(40); } catch (InterruptedException e) { }
            if (paused) signal(pids, 19); log("pause: thawed " + appName(pkg) + " " + (System.currentTimeMillis() - t0) + " ms to answer Android"); }
    }
    static void pauseWindow(boolean on) { // UI thread
        if (!on) { final View v = pauseView; pauseView = null; if (v == null) return; final WindowManager wm = pauseWm;
            try { WindowManager.LayoutParams lp = (WindowManager.LayoutParams) v.getLayoutParams(); lp.flags = (lp.flags | 8 | 16) & ~0x20000; wm.updateViewLayout(v, lp); } catch (Throwable t) { } // input goes back to the game at once
            if (v instanceof PauseView) ((PauseView) v).out(); ui.postDelayed(() -> { try { wm.removeView(v); } catch (Throwable t) { } }, 300); return; }
        if (pauseView != null) return;
        try { fonts(); // before any text: drawing first and loading the font map later aborts the process
            Object[] dw = displayWin(0); WindowManager wm = (WindowManager) dw[1]; int w = (Integer) dw[2], h = (Integer) dw[3];
            final boolean light = autoPause; final String game = sPkg == null ? "" : gameTitle(sPkg);
            PauseView v = new PauseView((android.content.Context) dw[0], light, game);
            v.setFocusable(true); v.setFocusableInTouchMode(true);
            for (int type : new int[]{2024, 2015}) try { // focusable + touchable: takes the game's input (2038 is refused for this process)
                // ALT_FOCUSABLE_IM 0x20000: focusable but never an input-method target. Without it the window's focus changes ran
                // InputMethodManager -> AutofillManager -> DeviceConfig on our thread, which needs an Application app_process doesn't
                // have: NullPointerException (or SecurityException) on the UI thread = the daemon SIGKILLed itself on pause/resume
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, type, 256 | 512 | 0x20000, -3);
                lp.gravity = 48 | 3; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerPause"); /* NOT hwAccel: the flags change on resume (updateViewLayout) killed the whole daemon (SIGKILL) mid fade when hardware drawn */ wm.addView(v, lp); pauseWm = wm; pauseView = v; v.requestFocus(); v.in(); break;
            } catch (Throwable t) { java.io.StringWriter sw = new java.io.StringWriter(); t.printStackTrace(new java.io.PrintWriter(sw)); log("pause window " + type + ": " + sw); if (pauseView == v) break; } // added already (a later call threw): don't add it twice
        } catch (Throwable t) { log("pause window: " + t); }
    }
    // pause screen (v5.0): scrim eases in, the badge pops (overshoot) while its ring draws round, the two bars grow, "Paused" and the game
    // name rise in turn; on resume it swells and fades (0.26 s) with input already back on the game. Real-time durations (not the system
    // animation scale). Touches are absorbed: a tap meant for a touch game (Roblox) used to resume it at once. Start or Thor Manager resume.
    static class PauseView extends View {
        final boolean light; final String game; final android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.RectF rf = new android.graphics.RectF(); float k, o, shadeH; android.graphics.Shader shade; boolean startDown;
        PauseView(android.content.Context c, boolean light, String game) { super(c); this.light = light; this.game = game; }
        static long real(long ms) { float ds = android.animation.ValueAnimator.getDurationScale(); return (long) (ms / (ds > 0.05f ? ds : 1)); }
        void in() { android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0, 1); va.setDuration(real(650)); va.setInterpolator(new android.view.animation.LinearInterpolator());
            va.addUpdateListener(an -> { k = (Float) an.getAnimatedValue(); invalidate(); }); va.start(); }
        public void out() { android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0, 1); va.setDuration(real(260)); va.setInterpolator(new android.view.animation.LinearInterpolator());
            va.addUpdateListener(an -> { o = (Float) an.getAnimatedValue(); invalidate(); }); va.start(); }
        @Override protected void onDraw(android.graphics.Canvas c) {
            float W = getWidth(), Hh = getHeight(), cx = W / 2, cy = Hh * 0.42f, s = Hh / 1080f, fo = 1 - o * o, sc0 = 1 + 0.25f * o;
            float sk = Face.seg(k, 0, 0.45f) * fo;
            if (shade == null || shadeH != Hh) { shadeH = Hh; shade = new android.graphics.LinearGradient(0, 0, 0, Hh, light ? new int[]{0x40000000, 0x99000000} : new int[]{0xA0000000, 0xE6000000}, null, android.graphics.Shader.TileMode.CLAMP); }
            pt.setColor(0xFF000000); pt.setShader(shade); pt.setAlpha((int) (255 * sk)); c.drawRect(0, 0, W, Hh, pt); pt.setShader(null); pt.setAlpha(255);
            float r = (light ? 64 : 92) * s, bk = Face.back(k, 0.08f, 0.6f), bs = (0.5f + 0.5f * bk) * sc0; int fa = (int) (255 * Face.seg(k, 0.08f, 0.35f) * fo);
            c.save(); c.scale(bs, bs, cx, cy);
            pt.setStyle(android.graphics.Paint.Style.FILL); pt.setColor(0x26FFFFFF); pt.setAlpha(fa * 0x26 / 255); c.drawCircle(cx, cy, r, pt);
            pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(3 * s); pt.setStrokeCap(android.graphics.Paint.Cap.ROUND); pt.setColor(0xCCFFFFFF); pt.setAlpha(fa * 0xCC / 255);
            rf.set(cx - r, cy - r, cx + r, cy + r); c.drawArc(rf, -90, 360 * Face.seg(k, 0.1f, 0.7f), false, pt); pt.setStyle(android.graphics.Paint.Style.FILL);
            float gk = Face.seg(k, 0.25f, 0.7f), bw = r * 0.2f, bh = r * 0.8f * gk; pt.setColor(0xFFFFFFFF); pt.setAlpha(fa);
            c.drawRoundRect(cx - bw * 1.9f, cy - bh / 2, cx - bw * 0.6f, cy + bh / 2, bw / 2, bw / 2, pt); c.drawRoundRect(cx + bw * 0.6f, cy - bh / 2, cx + bw * 1.9f, cy + bh / 2, bw / 2, bw / 2, pt);
            c.restore();
            float tk = Face.seg(k, 0.35f, 0.8f); if (Dash.R7 != null) pt.setTypeface(Dash.R7);
            pt.setTextSize((light ? 56 : 84) * s); pt.setColor(0xFFFFFFFF); pt.setAlpha((int) (255 * tk * fo)); String a = "Paused"; c.drawText(a, cx - pt.measureText(a) / 2, cy + r + (light ? 80 : 120) * s + (1 - tk) * 24 * s, pt);
            if (Dash.R4 != null) pt.setTypeface(Dash.R4);
            float nk = Face.seg(k, 0.45f, 0.9f); pt.setTextSize(36 * s); pt.setColor(0xFFB8B8B8); pt.setAlpha((int) (255 * nk * fo)); if (!game.isEmpty() && !light) c.drawText(game, cx - pt.measureText(game) / 2, cy + r + 176 * s + (1 - nk) * 20 * s, pt);
            pt.setTextSize(30 * s); pt.setColor(0xFF8A8A8A); pt.setAlpha((int) (255 * Face.seg(k, 0.6f, 1f) * fo));
            String b = light ? "Resumes when you leave Game settings" : "Press Start, or Resume on the bottom screen"; c.drawText(b, cx - pt.measureText(b) / 2, Hh - 90 * s, pt); pt.setAlpha(255);
        }
        @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) { if (volKey(e)) return true; if (e.getKeyCode() == 108) { if (e.getAction() == 0) startDown = true; else if (startDown) { startDown = false; requestPause(false, "Start button"); } } return true; } // a Start already held when the pause came doesn't count; no key reaches the frozen game
        @Override public boolean onTouchEvent(android.view.MotionEvent e) { return true; } // absorbed
    }
    // ---- Screenshot (top screen) to Pictures/Screenshots, and instant replay: 20 s screen recordings in a ring of two (720p, hardware
    // encoder, no audio), only while turned on, in a game, screen awake. Save = the finished previous part + the current part, cut now.
    static String topSf;
    static String topSf() { if (topSf == null) { Matcher m = Pattern.compile("Display (\\d+) \\(HWC display 0\\)").matcher(sh("dumpsys SurfaceFlinger --display-id")); topSf = m.find() ? m.group(1) : ""; } return topSf; }
    // Shown time (Thor Manager header, standby clock): Android's own 12/24-hour setting (Settings > Date & time, locale default when unset)
    // and Android's current time zone. An app gets ACTION_TIMEZONE_CHANGED and its ActivityThread resets the zone; this app_process daemon
    // gets neither, so the zone is compared with persist.sys.timezone (at most once a second, only while a clock is on screen) and reset
    static long clkAt, locAt; static boolean clk24 = true;
    static void clockSync() {
        long n = System.currentTimeMillis(); if (n - clkAt < 1000 && n >= clkAt) return; clkAt = n;
        try { String z = (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, "persist.sys.timezone");
            if (z != null && !z.isEmpty() && !z.equals(TimeZone.getDefault().getID())) { TimeZone.setDefault(null); log("clock: time zone now " + TimeZone.getDefault().getID()); } }
        catch (ReflectiveOperationException | LinkageError e) { } // not Android (PC test): the JVM's zone
        if (n - locAt > 60000 || n < locAt) { locAt = n; // system language (date names on the standby clock): Android's live configuration; the process default is fixed at start
            try { Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null); Object cf = am.getClass().getMethod("getConfiguration").invoke(am);
                Object ls = cf.getClass().getMethod("getLocales").invoke(cf); Locale l = (Locale) ls.getClass().getMethod("get", int.class).invoke(ls, 0);
                if (l != null && !l.equals(Locale.getDefault())) { Locale.setDefault(l); log("clock: language now " + l.toLanguageTag()); } }
            catch (ReflectiveOperationException | LinkageError | ClassCastException e) { } }
        if (ctx != null) try { clk24 = (Boolean) Class.forName("android.text.format.DateFormat").getMethod("is24HourFormat", Class.forName("android.content.Context")).invoke(null, ctx); }
        catch (ReflectiveOperationException | LinkageError | ClassCastException e) { }
    }
    static String clockText(Date d) { clockSync(); return new java.text.SimpleDateFormat(clk24 ? "HH:mm" : "h:mm").format(d); }
    static String stamp(String pkg) { return (pkg == null ? "Thor" : appName(pkg).replaceAll("[^A-Za-z0-9]+", "")) + "_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date()); }
    static volatile String lastSaved;
    static void flash() { ui.post(() -> { try {
        Object[] dw = displayWin(0); WindowManager wm = (WindowManager) dw[1]; View v = new View((android.content.Context) dw[0]); v.setBackgroundColor(0x88FFFFFF);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams((Integer) dw[2], (Integer) dw[3], 2015, 8 | 16 | 256 | 512, -3); lp.gravity = 48 | 3; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerFlash");
        wm.addView(v, lp); ui.postDelayed(() -> { try { wm.removeView(v); } catch (Throwable t) { } }, 160);
    } catch (Throwable t) { log("flash: " + t); } }); }
    // screenshot animation (v5.0): quick white flash, then the shot shrinks into the bottom-right corner with a white frame and fades.
    // Not focusable or touchable; drawn after the capture, so it's never in the picture.
    static void shotAnim(final android.graphics.Bitmap bm) { ui.post(() -> { try {
        Object[] dw = displayWin(0); WindowManager wm = (WindowManager) dw[1]; final float[] t = {0};
        final android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
        final android.graphics.Path clip = new android.graphics.Path(); final android.graphics.RectF rf = new android.graphics.RectF();
        View v = new View((android.content.Context) dw[0]) { protected void onDraw(android.graphics.Canvas c) {
            float x = t[0], w = getWidth(), h = getHeight(), k = h / 1080f;
            if (x < 0.18f) { pt.setColor(((int) (0xA0 * (1 - x / 0.18f)) << 24) | 0xFFFFFF); c.drawRect(0, 0, w, h, pt); }
            if (bm == null) return;
            float e = Math.min(1, Math.max(0, (x - 0.06f) / 0.4f)); e = 1 - (1 - e) * (1 - e) * (1 - e); // ease-out cubic
            float sc = 1 - 0.76f * e, tw = w * sc, th = h * sc, m = 40 * k, l = (w - tw - m) * e, tp = (h - th - m) * e, rad = 28 * k * e;
            int a = x > 0.82f ? (int) (255 * Math.max(0, 1 - (x - 0.82f) / 0.18f)) : 255;
            rf.set(l, tp, l + tw, tp + th); clip.reset(); clip.addRoundRect(rf, rad, rad, android.graphics.Path.Direction.CW);
            pt.setAlpha(a); c.save(); c.clipPath(clip); c.drawBitmap(bm, null, rf, pt); c.restore();
            pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(5 * k); pt.setColor(0xFFFFFF | (a << 24)); c.drawRoundRect(rf, rad, rad, pt); pt.setStyle(android.graphics.Paint.Style.FILL);
        } };
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams((Integer) dw[2], (Integer) dw[3], 2015, 8 | 16 | 256 | 512, -3); lp.gravity = 48 | 3; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerShot");
        wm.addView(v, lp);
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0, 1); va.setDuration(1500); va.setInterpolator(new android.view.animation.LinearInterpolator());
        va.addUpdateListener(an -> { t[0] = (Float) an.getAnimatedValue(); v.invalidate(); });
        va.addListener(new android.animation.AnimatorListenerAdapter() { public void onAnimationEnd(android.animation.Animator an) { try { wm.removeView(v); } catch (Throwable x) { } } }); // no recycle: a frame still queued drew it after (UI error); the GC frees it
        va.start();
    } catch (Throwable t) { log("shot anim: " + t); flash(); } }); }
    static volatile boolean shotFly; static final float[] flyFrom = new float[4]; // set by the Screenshot button: where the flight starts
    static final int FLY_POP = 190, FLY_UP = 560; // bottom screen: pop out of the button (ms), gone off the top edge (ms)
    static float[] fitIn(float bw, float bh, float mw, float mh) { float k = Math.min(mw / bw, mh / bh); return new float[]{bw * k, bh * k}; }
    static float backOut(float x) { float c = 1.5f, u = x - 1; return 1 + (c + 1) * u * u * u + c * u * u; } // ease out with a small overshoot
    // a picture card: soft shadow, rounded corners, thin white frame
    static void shotCard(android.graphics.Canvas c, android.graphics.Bitmap bm, float cx, float cy, float w, float h, float rad, float k, int a, android.graphics.Paint pt) {
        android.graphics.RectF r = new android.graphics.RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2);
        pt.setStyle(android.graphics.Paint.Style.FILL);
        for (int i = 3; i >= 1; i--) { pt.setColor(((int) (a * 0.10f) << 24)); float g = i * 7 * k; c.drawRoundRect(r.left - g, r.top - g + 10 * k, r.right + g, r.bottom + g + 10 * k, rad + g, rad + g, pt); }
        android.graphics.Path clip = new android.graphics.Path(); clip.addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW);
        pt.setColor(0xFF000000); pt.setAlpha(a); c.save(); c.clipPath(clip); c.drawBitmap(bm, null, r, pt); c.restore();
        pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(4 * k); pt.setColor((a << 24) | 0xFFFFFF); c.drawRoundRect(r, rad, rad, pt); pt.setStyle(android.graphics.Paint.Style.FILL);
    }
    // top screen half of the flight (v5.5, user): the card comes up from the bottom edge, settles big in the middle over a soft dim,
    // then tucks into the bottom-right corner and fades, like the plain screenshot animation
    static void shotFlyTop(final android.graphics.Bitmap bm) { try {
        Object[] dw = displayWin(0); WindowManager wm = (WindowManager) dw[1]; final float[] t = {0}; final long T = 1750;
        final android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
        View v = new View((android.content.Context) dw[0]) { protected void onDraw(android.graphics.Canvas c) {
            float ms = t[0] * T, w = getWidth(), h = getHeight(), k = h / 1080f;
            float[] big = fitIn(bm.getWidth(), bm.getHeight(), w * 0.52f, h * 0.66f), in = fitIn(bm.getWidth(), bm.getHeight(), 600 * k, 460 * k);
            float cw, ch, cx = w / 2, cy, a = 255, dimA;
            if (ms < 520) { float e = backOut(ms / 520); cw = in[0] + (big[0] - in[0]) * e; ch = in[1] + (big[1] - in[1]) * e; float y0 = h + in[1] / 2 + 10 * k; cy = y0 + (h * 0.47f - y0) * e; dimA = Math.min(1, ms / 520) * 0x58; }
            else if (ms < 1050) { cw = big[0]; ch = big[1]; cy = h * 0.47f; dimA = 0x58; }
            else { float u = Math.min(1, (ms - 1050) / 420), e = u < 0.5f ? 4 * u * u * u : 1 - (float) Math.pow(-2 * u + 2, 3) / 2; // ease in-out
                float[] sm = fitIn(bm.getWidth(), bm.getHeight(), w * 0.22f, h * 0.30f); float m = 40 * k;
                cw = big[0] + (sm[0] - big[0]) * e; ch = big[1] + (sm[1] - big[1]) * e; cx = w / 2 + (w - m - sm[0] / 2 - w / 2) * e; cy = h * 0.47f + (h - m - sm[1] / 2 - h * 0.47f) * e;
                dimA = 0x58 * (1 - e); if (ms > 1470) a = 255 * Math.max(0, 1 - (ms - 1470) / 280f); }
            pt.setStyle(android.graphics.Paint.Style.FILL); pt.setColor(((int) dimA) << 24); c.drawRect(0, 0, w, h, pt);
            shotCard(c, bm, cx, cy, cw, ch, 26 * k, k, (int) a, pt);
        } };
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams((Integer) dw[2], (Integer) dw[3], 2015, 8 | 16 | 256 | 512, -3); lp.gravity = 48 | 3; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerShot"); hwAccel(lp);
        wm.addView(v, lp);
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0, 1); va.setDuration(T); va.setInterpolator(new android.view.animation.LinearInterpolator());
        va.addUpdateListener(an -> { t[0] = (Float) an.getAnimatedValue(); v.invalidate(); });
        va.addListener(new android.animation.AnimatorListenerAdapter() { public void onAnimationEnd(android.animation.Animator an) { try { wm.removeView(v); } catch (Throwable x) { } } });
        va.start();
    } catch (Throwable t) { log("shot fly: " + t); shotAnim(bm); } }
    // GALLERY VIEWER (v5.5, user 2026-12-13): a tapped screenshot flies up out of its tile on the bottom screen (drawFly) and on into
    // this full-size viewer on the top screen; the X (top right) clicks, the picture drops back off the bottom edge and lands in its tile
    static volatile View galTopV; static volatile Runnable galTopClose, galTopX; static volatile String galTopFor;
    static void haptic(int effect) { Object c = ctx; if (c == null) return; new Thread(() -> { try { Object v = c.getClass().getMethod("getSystemService", String.class).invoke(c, "vibrator"); Class<?> ve = Class.forName("android.os.VibrationEffect");
        v.getClass().getMethod("vibrate", ve).invoke(v, ve.getMethod("createPredefined", int.class).invoke(null, effect)); } catch (Throwable t) { } }, "haptic").start(); } // 0 = EFFECT_CLICK
    static void galTop(final android.graphics.Bitmap th, final String f, final boolean back) { try {
        Runnable old = galTopClose; if (old != null) old.run(); // another picture: the open one goes first (no landing)
        Object[] dw = displayWin(0); final WindowManager wm = (WindowManager) dw[1]; final long[] at = {System.currentTimeMillis(), 0}; final android.graphics.Bitmap[] big = {null};
        final android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
        final View[] self = {null};
        View v = new View((android.content.Context) dw[0]) { protected void onDraw(android.graphics.Canvas c) {
            long now = System.currentTimeMillis(); float w = getWidth(), h = getHeight(), k = h / 1080f;
            float[] full = fitIn(th.getWidth(), th.getHeight(), w * 0.94f, h * 0.84f), in = fitIn(th.getWidth(), th.getHeight(), 600 * k, 460 * k);
            float cw, ch, cy, dim, xa; boolean moving;
            if (at[1] == 0) { long t = now - at[0]; float u = Math.min(1, t / 520f), e = backOut(u); // up from the bottom edge, settling in the middle
                cw = in[0] + (full[0] - in[0]) * e; ch = in[1] + (full[1] - in[1]) * e; float y0 = h + in[1] / 2 + 10 * k; cy = y0 + (h * 0.5f - y0) * e;
                dim = 0xE0 * Math.min(1, u * 1.5f); xa = Math.max(0, Math.min(1, (t - 360) / 220f)); moving = t < 620; }
            else { float u = Math.min(1, (now - at[1]) / 380f), e = u * u * u, s2 = Math.min(1, u * 1.3f); // down off the bottom edge, speeding up
                cw = full[0] + (in[0] - full[0]) * s2; ch = full[1] + (in[1] - full[1]) * s2; cy = h * 0.5f + (h + in[1] / 2 + 40 * k - h * 0.5f) * e;
                dim = 0xE0 * (1 - u); xa = Math.max(0, 1 - u * 4); moving = u < 1;
                if (u >= 1) { post(() -> { try { wm.removeView(self[0]); } catch (Throwable x) { } }); return; } }
            pt.setStyle(android.graphics.Paint.Style.FILL); pt.setColor(((int) dim) << 24); c.drawRect(0, 0, w, h, pt);
            android.graphics.Bitmap bm = big[0] != null ? big[0] : th;
            shotCard(c, bm, w / 2, cy, cw, ch, 24 * k, k, 255, pt);
            if (xa > 0) { float xr = 34 * k * (0.7f + 0.3f * backOut(xa)), xx = w - 72 * k, xy = 72 * k;
                pt.setColor(((int) (0xD0 * xa) << 24) | 0x202020); c.drawCircle(xx, xy, xr, pt);
                pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(4.5f * k); pt.setStrokeCap(android.graphics.Paint.Cap.ROUND); pt.setColor(((int) (255 * xa) << 24) | 0xFFFFFF);
                float d = xr * 0.38f; c.drawLine(xx - d, xy - d, xx + d, xy + d, pt); c.drawLine(xx - d, xy + d, xx + d, xy - d, pt); pt.setStrokeCap(android.graphics.Paint.Cap.BUTT); pt.setStyle(android.graphics.Paint.Style.FILL); }
            if (moving) invalidate();
        } };
        self[0] = v;
        final Runnable close = () -> { if (at[1] != 0) return; at[1] = System.currentTimeMillis(); if (galTopV == v) { galTopV = null; galTopClose = null; galTopX = null; } v.invalidate(); };
        final Runnable x = () -> { if (at[1] != 0) return; haptic(0); close.run(); if (back) { Dash d = dash; if (d != null) d.flyBack(th, f, 260); } }; // X: click, drop away, land in the tile
        v.setOnTouchListener((vv, e) -> { // the X (generous target); everything else is held so the game underneath gets no taps
            if (e.getActionMasked() == 1) { float k = vv.getHeight() / 1080f; if (Math.hypot(e.getX() - (vv.getWidth() - 72 * k), e.getY() - 72 * k) < 70 * k) x.run(); }
            return true; });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams((Integer) dw[2], (Integer) dw[3], 2024, 8 | 256 | 512, -3); lp.gravity = 48 | 3; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerViewer"); /* 2024: Android forces 2015 (secure overlay) NOT_TOUCHABLE, the X got no taps */ hwAccel(lp);
        wm.addView(v, lp); galTopV = v; galTopClose = close; galTopX = x;
        new Thread(() -> { android.graphics.Bitmap b = thumbOf(f, 1); if (b != null) ui.post(() -> { big[0] = b; v.invalidate(); }); }, "galbig").start(); // full size: sharp once it's loaded
    } catch (Throwable t) { log("gallery viewer: " + t); } }
    static void scan(String f) { sh("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d 'file://" + f + "' >/dev/null 2>&1"); }
    // v5.7 (user): screenshots go in a folder per game, Pictures/Screenshots/<Game name>/. The name keeps letters, digits, spaces and . _ -
    // (accents dropped: "Pokémon" -> "Pokemon"), so it is safe in shell commands and the app bridge (which sends spaces as %20)
    static String shotFolder(String pkg) {
        String n = pkg == null ? "" : nameOf(pkg);
        n = java.text.Normalizer.normalize(n, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "").replaceAll("[^A-Za-z0-9 ._-]+", " ").replaceAll("\\s+", " ").replaceAll("^[ .]+|[ .]+$", "");
        if (n.length() > 60) n = n.substring(0, 60).trim();
        return n.isEmpty() ? "Thor" : n;
    }
    static String shotDir(String pkg) { return "/sdcard/Pictures/Screenshots/" + shotFolder(pkg); }
    static volatile boolean shotBusy;
    // in-process capture (SurfaceControl, ~30 ms) shown at once; the PNG is written after (screencap through a shell + decoding the file again
    // took 3-7 s). The pause screen is hidden for the capture: shots from Game settings (game auto-paused) came out as the pause screen
    static void screenshot() {
        if (shotBusy) return; shotBusy = true; long t0 = System.currentTimeMillis();
        try {
            final String gp = sPkg != null ? sPkg : vis[0], dir = shotDir(gp), f = dir + "/ThorTuner_" + stamp(gp) + ".png";
            android.graphics.Bitmap bm = null; final View pv = pauseView; final Dash dv = dash; boolean both = shotBoth();
            boolean fly = shotFly && dv != null; shotFly = false; final float[] from = flyFrom.clone();
            try {
                // the pause screen hides for the top capture. Thor Manager is on the bottom screen, so it hides only for the bottom capture
                // (user 2026-12-13: it hid for the whole shot = a blank bottom screen for up to 1 s, even for top-only shots) and fades back
                if (pv != null) { java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
                    ui.post(() -> { pv.setVisibility(4); l.countDown(); }); l.await(500, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(50); }
                long c0 = System.currentTimeMillis(); bm = captureBitmap(capTok());
                if (both && bm != null) { android.graphics.Bitmap bb = null;
                    if (dv != null) { java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
                        ui.post(() -> { dv.setVisibility(4); l.countDown(); }); l.await(500, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(100); }
                    try { bb = captureBitmap(botTok()); } catch (Throwable t) { log("screenshot bottom: " + t); }
                    finally { if (dv != null) ui.post(() -> { if (dash == dv) { dv.setAlpha(0.4f); dv.setVisibility(0); dv.animate().alpha(1f).setDuration(160).start(); } }); }
                    if (bb != null && blank(bb)) { bb.recycle(); log("screenshot: bottom screen empty, saved the top screen"); } // silent: every top-screen-only game would show it // a game on the top screen only leaves nothing under Thor Manager
                    else if (bb != null) { android.graphics.Bitmap st = stack(bm, bb); bm.recycle(); bb.recycle(); bm = st; } else note("Bottom screen not captured: saved the top screen"); }
                log("screenshot: captured in " + (System.currentTimeMillis() - c0) + " ms" + (both ? " (both screens)" : ""));
            } catch (Throwable t) { log("screenshot capture: " + t); }
            finally { ui.post(() -> { if (pv != null && pauseView == pv) pv.setVisibility(0); if (dv != null && dash == dv && dv.getVisibility() != 0) { dv.setAlpha(1f); dv.setVisibility(0); } }); }
            if (bm == null) { // fallback: the old shell path
                String id = topSf(); sh("mkdir -p '" + dir + "'; screencap " + (id.isEmpty() ? "" : "-d " + id + " ") + "-p '" + f + "'");
                if (new File(f).length() > 0) { android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options(); o.inSampleSize = 3; shotAnim(android.graphics.BitmapFactory.decodeFile(f, o)); shotDone(f, t0); } else note("Screenshot failed");
                return; }
            android.graphics.Bitmap sm = android.graphics.Bitmap.createScaledBitmap(bm, bm.getWidth() / 3, bm.getHeight() / 3, true);
            if (fly) { // from the Screenshot button: the shot flies up out of the bottom screen and on into the top screen
                ui.post(() -> { Dash d = dash; if (d == null) { shotAnim(sm); return; } System.arraycopy(from, 0, d.flyR, 0, 4); d.flyFlash = true; d.flyBm = sm; d.flyAt = System.currentTimeMillis(); d.animUntil = d.flyAt + FLY_UP + 100; d.kick(); }); // kick: Thor Manager may be on its 1 s redraw, the flight needs 60 fps from the first frame
                ui.postDelayed(() -> shotFlyTop(sm), FLY_UP - 70); // the top part starts just as the card leaves the bottom screen
            } else shotAnim(sm);
            new File(dir).mkdirs();
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) { bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o); } catch (Throwable t) { log("screenshot save: " + t); new File(f).delete(); }
            bm.recycle();
            if (new File(f).length() > 0) shotDone(f, t0); else note("Screenshot failed");
        } finally { shotBusy = false; }
    }
    static void shotDone(String f, long t0) { scan(f); lastSaved = "Screenshot " + new File(f).getName(); note("Screenshot saved to Pictures/Screenshots/" + new File(f).getParentFile().getName()); log("screenshot " + f + " (" + (System.currentTimeMillis() - t0) + " ms)"); }
    static Object capTok() throws Exception { if (capTok == null) capTok = Class.forName("android.view.SurfaceControl").getMethod("getInternalDisplayToken").invoke(null); return capTok; }
    static Object botTok() throws Exception { // the other physical display (the bottom screen)
        Class<?> sc = Class.forName("android.view.SurfaceControl"); Object top = capTok();
        for (long id : (long[]) sc.getMethod("getPhysicalDisplayIds").invoke(null)) { Object t = sc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, id); if (t != null && !t.equals(top)) return t; }
        throw new IllegalStateException("no bottom display token");
    }
    static boolean shotBoth() { return !"top".equals(user.getProperty("shotbot")); } // v5.5 (user): both screens is the default; shotbot=top = top only
    static boolean blank(android.graphics.Bitmap b) { // all black on a 24x24 grid
        for (int y = 0; y < 24; y++) for (int x = 0; x < 24; x++) { int c = b.getPixel(x * (b.getWidth() - 1) / 23, y * (b.getHeight() - 1) / 23); if (((c >> 16) & 255) + ((c >> 8) & 255) + (c & 255) > 30) return false; }
        return true;
    }
    // both screens as one picture: top, bottom centred under it, black around (like a dual-screen handheld shot)
    static android.graphics.Bitmap stack(android.graphics.Bitmap a, android.graphics.Bitmap b) {
        int w = Math.max(a.getWidth(), b.getWidth()); android.graphics.Bitmap o = android.graphics.Bitmap.createBitmap(w, a.getHeight() + b.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(o); c.drawColor(0xFF000000);
        c.drawBitmap(a, (w - a.getWidth()) / 2f, 0, null); c.drawBitmap(b, (w - b.getWidth()) / 2f, a.getHeight(), null); return o;
    }
    static android.graphics.Bitmap captureBitmap(Object tok) throws Exception { // one screen at full size, software ARGB copy
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        Class<?> b = Class.forName("android.view.SurfaceControl$DisplayCaptureArgs$Builder");
        Object args = b.getMethod("build").invoke(b.getConstructor(Class.forName("android.os.IBinder")).newInstance(tok));
        Object shot = sc.getMethod("captureDisplay", args.getClass()).invoke(null, args); if (shot == null) return null;
        android.graphics.Bitmap hw = (android.graphics.Bitmap) shot.getClass().getMethod("asBitmap").invoke(shot), bm = hw == null ? null : hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
        try { Object hb = shot.getClass().getMethod("getHardwareBuffer").invoke(shot); hb.getClass().getMethod("close").invoke(hb); } catch (Throwable t) { }
        if (hw != null) hw.recycle(); return bm;
    }
    // ---------------- Top screen views (v5.8): parts of the top screen shown live on the bottom screen, in Thor Manager's place.
    // WindowManager.mirrorDisplay(0) hands out a mirror of the top screen's windows that SurfaceFlinger composes a second time on the
    // bottom screen: no copies through the CPU, the game's own frame rate. Each view is one mirror, cropped to the part chosen and
    // scaled, parented under Thor Manager's window at a negative z: Thor Manager's (translucent) buffer lies over it, black with
    // round holes where the views are, and draws the buttons on top. Root only (READ_FRAME_BUFFER); both screens share rotation 1.
    static Class<?> scC; static Constructor<?> txNew, scNew; static Method txReparent, txLayer, txCrop, txMatrix, txPos, txShow, txRemove, txApply, scRelease, scValid, wmMirror; static Field scNative; static Object iwm;
    static void scInit() throws Exception {
        if (scC != null) return;
        Class<?> sc = Class.forName("android.view.SurfaceControl"), tx = Class.forName("android.view.SurfaceControl$Transaction"), rc = android.graphics.Rect.class;
        txNew = tx.getConstructor(); scNew = sc.getConstructor(); txReparent = tx.getMethod("reparent", sc, sc); txLayer = tx.getMethod("setLayer", sc, int.class); txCrop = tx.getMethod("setCrop", sc, rc);
        txMatrix = tx.getMethod("setMatrix", sc, float.class, float.class, float.class, float.class); txPos = tx.getMethod("setPosition", sc, float.class, float.class);
        txShow = tx.getMethod("show", sc); txRemove = tx.getMethod("remove", sc); txApply = tx.getMethod("apply"); scRelease = sc.getMethod("release"); scValid = sc.getMethod("isValid");
        scNative = sc.getDeclaredField("mNativeObject"); scNative.setAccessible(true);
        Object w = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
        wmMirror = w.getClass().getMethod("mirrorDisplay", int.class, sc); iwm = w; scC = sc;
    }
    static Object mirrorTop() throws Exception { scInit(); Object out = scNew.newInstance(); return (Boolean) wmMirror.invoke(iwm, 0, out) && (Boolean) scValid.invoke(out) ? out : null; }
    static int topW = 1920, topH = 1080; static boolean topSized;
    static void topSize() { if (topSized) return; try { Object[] w = displayWin(0); int a = (Integer) w[2], b = (Integer) w[3]; if (a > 0 && b > 0) { topW = a; topH = b; topSized = true; } } catch (Throwable t) { } }
    // views are kept per game as "x,y,w,h;..." in parts of the top screen (0-1), at most 4. v5.8.1: a view moved/resized on the bottom
    // screen adds ",bx,by,bw" (its left/top as parts of the bottom screen, its width as a part of the bottom width; the height follows
    // from the view's shape). Each view is float[7]; bw <= 0 = placed by vLayout.
    static float[] vNew(float x, float y, float w, float h) { return new float[]{x, y, w, h, 0, 0, 0}; }
    // v5.9 views take touches: {dst left, dst top, zoom, crop left, crop top} of view src shown at dst (same rounding as vApply's mirror)
    static float[] vMap(float[] src, float[] dst, int tw, int th) {
        int cl = Math.round(src[0] * tw), ct = Math.round(src[1] * th), cr = Math.round((src[0] + src[2]) * tw);
        return new float[]{dst[0], dst[1], (dst[2] - dst[0]) / Math.max(1, cr - cl), cl, ct}; }
    static float vTopX(float[] m, float x, int tw) { return Math.max(0, Math.min(tw - 1, m[3] + (x - m[0]) / m[2])); }
    static float vTopY(float[] m, float y, int th) { return Math.max(0, Math.min(th - 1, m[4] + (y - m[1]) / m[2])); }
    static float vCover(float[][] d, float W, float H) { int in = 0, n = 0; for (int i = 0; i < 32; i++) for (int j = 0; j < 28; j++) { float x = (i + 0.5f) * W / 32, y = (j + 0.5f) * H / 28; n++; for (float[] r : d) if (x >= r[0] && x <= r[2] && y >= r[1] && y <= r[3]) { in++; break; } } return in / (float) n; } // share of the screen under views
    static Method tObtain, tDisp, tRecycle, tInject; static Object tIm;
    // the bottom-screen touch replayed on the top screen (display 0) at the matching spot: every pointer, same action and times, so taps, holds, drags and pinches work
    static void injectTop(android.view.MotionEvent e, float[] m) { inject(e, m, 0, topW, topH); }
    static void inject(android.view.MotionEvent e, float[] m, int disp, int tw, int th) {
        try {
            if (tObtain == null) { if (pcC == null) { pcC = Class.forName("android.view.MotionEvent$PointerCoords"); ppC = Class.forName("android.view.MotionEvent$PointerProperties"); }
                Class<?> me = Class.forName("android.view.MotionEvent");
                tObtain = me.getMethod("obtain", long.class, long.class, int.class, int.class, java.lang.reflect.Array.newInstance(ppC, 0).getClass(), java.lang.reflect.Array.newInstance(pcC, 0).getClass(), int.class, int.class, float.class, float.class, int.class, int.class, int.class, int.class);
                tDisp = me.getMethod("setDisplayId", int.class); tRecycle = me.getMethod("recycle");
                tIm = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null);
                tInject = tIm.getClass().getMethod("injectInputEvent", Class.forName("android.view.InputEvent"), int.class); }
            int n = Math.min(10, e.getPointerCount()); Object pa = java.lang.reflect.Array.newInstance(pcC, n), ra = java.lang.reflect.Array.newInstance(ppC, n);
            for (int i = 0; i < n; i++) { Object pc = pcC.newInstance(), pp = ppC.newInstance();
                ppC.getField("id").setInt(pp, e.getPointerId(i)); ppC.getField("toolType").setInt(pp, 1); // TOOL_TYPE_FINGER
                pcC.getField("x").setFloat(pc, vTopX(m, e.getX(i), tw)); pcC.getField("y").setFloat(pc, vTopY(m, e.getY(i), th));
                pcC.getField("pressure").setFloat(pc, 1f); pcC.getField("size").setFloat(pc, 1f);
                java.lang.reflect.Array.set(pa, i, pc); java.lang.reflect.Array.set(ra, i, pp); }
            Object ev = tObtain.invoke(null, e.getDownTime(), e.getEventTime(), e.getAction(), n, ra, pa, 0, 0, 1f, 1f, 0, 0, 0x1002, 0); // SOURCE_TOUCHSCREEN
            tDisp.invoke(ev, disp); tInject.invoke(tIm, ev, 0); tRecycle.invoke(ev); // async: the UI thread never waits on the game
        } catch (Throwable t) { log("views touch: " + (t instanceof InvocationTargetException ? t.getCause() : t)); }
    }
    static List<float[]> vParse(String v) {
        List<float[]> l = new ArrayList<>(); if (v == null) return l;
        for (String r : v.split(";")) { String[] a = r.split(","); if (a.length != 4 && a.length != 7) continue;
            try { float x = Float.parseFloat(a[0]), y = Float.parseFloat(a[1]), w = Float.parseFloat(a[2]), h = Float.parseFloat(a[3]);
                if (w >= 0.02f && h >= 0.02f && x >= 0 && y >= 0 && x + w <= 1.001f && y + h <= 1.001f) { float[] o = vNew(x, y, Math.min(w, 1 - x), Math.min(h, 1 - y));
                    if (a.length == 7) { float bx = Float.parseFloat(a[4]), by = Float.parseFloat(a[5]), bw = Float.parseFloat(a[6]);
                        if (bw >= 0.02f && bw <= 1.001f && bx >= 0 && by >= 0 && bx <= 1 && by <= 1) { o[4] = bx; o[5] = by; o[6] = Math.min(1, bw); } }
                    l.add(o); } } catch (NumberFormatException e) { }
            if (l.size() == 4) break; }
        return l; }
    static String vFormat(List<float[]> l) { StringBuilder b = new StringBuilder(); for (float[] r : l) { b.append(b.length() > 0 ? ";" : "").append(String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f", r[0], r[1], r[2], r[3]));
        if (r.length >= 7 && r[6] > 0) b.append(String.format(Locale.US, ",%.4f,%.4f,%.4f", r[4], r[5], r[6])); } return b.toString(); }
    // where each view goes: its own placement if it has one (kept on screen, shrunk if its shape no longer fits), else vLayout's cell
    static float[][] vPlace(List<float[]> regs, int tw, int th, float W, float H, float m, float gap) {
        int n = Math.min(4, regs.size()); float[][] auto = vLayout(regs, tw, th, m, m, W - m, H - m, gap), out = new float[n][];
        for (int i = 0; i < n; i++) { float[] g = regs.get(i);
            if (g.length < 7 || g[6] <= 0) { out[i] = auto[i]; continue; }
            float asp = Math.max(1e-3f, g[2] * tw) / Math.max(1e-3f, g[3] * th), w = Math.min(W, g[6] * W), h = w / asp;
            if (h > H) { h = H; w = h * asp; }
            float x = Math.max(0, Math.min(W - w, g[4] * W)), y = Math.max(0, Math.min(H - h, g[5] * H)); out[i] = new float[]{x, y, x + w, y + h}; }
        return out; }
    // views added after others were moved/resized: each gets the biggest free spot (no overlap) instead of vLayout's cell over the others
    static void vFill(List<float[]> regs, int tw, int th, float W, float H, float m) {
        boolean any = false; for (float[] r : regs) if (r[6] > 0) any = true; if (!any) return;
        float[][] cur = vPlace(regs, tw, th, W, H, m, m); List<float[]> taken = new ArrayList<>();
        for (int i = 0; i < cur.length; i++) if (regs.get(i)[6] > 0) taken.add(cur[i]);
        for (int i = 0; i < cur.length; i++) { float[] r = regs.get(i); if (r[6] > 0) continue;
            float asp = Math.max(1e-3f, r[2] * tw) / Math.max(1e-3f, r[3] * th); float[] got = null;
            for (float w = Math.min(W - 2 * m, (H - 2 * m) * asp); got == null && w >= 80 && w / asp >= 45; w *= 0.92f) { float h = w / asp;
                for (float y = m; got == null && y + h <= H - m + 0.5f; y += 12) for (float x = m; x + w <= W - m + 0.5f; x += 12) { boolean free = true;
                    for (float[] q : taken) if (x < q[2] + m && q[0] < x + w + m && y < q[3] + m && q[1] < y + h + m) { free = false; break; }
                    if (free) { got = new float[]{x, y, x + w, y + h}; break; } } }
            if (got == null) continue; // no room: left to vLayout (it may overlap)
            r[4] = got[0] / W; r[5] = got[1] / H; r[6] = (got[2] - got[0]) / W; taken.add(got); } }
    // where the views go on the bottom screen: cells (parts of the area) for 1-4 views in a few arrangements; the one that shows
    // the most picture wins (each view keeps its shape, centred in its cell). With 3, each view is tried in the big cell.
    static final float[][][][] VL = {
        {{{0, 0, 1, 1}}},
        {{{0, 0, .5f, 1}, {.5f, 0, 1, 1}}, {{0, 0, 1, .5f}, {0, .5f, 1, 1}}},
        {{{0, 0, 1 / 3f, 1}, {1 / 3f, 0, 2 / 3f, 1}, {2 / 3f, 0, 1, 1}}, {{0, 0, 1, 1 / 3f}, {0, 1 / 3f, 1, 2 / 3f}, {0, 2 / 3f, 1, 1}},
         {{0, 0, .6f, 1}, {.6f, 0, 1, .5f}, {.6f, .5f, 1, 1}}, {{0, 0, 1, .6f}, {0, .6f, .5f, 1}, {.5f, .6f, 1, 1}}},
        {{{0, 0, .5f, .5f}, {.5f, 0, 1, .5f}, {0, .5f, .5f, 1}, {.5f, .5f, 1, 1}}, {{0, 0, .25f, 1}, {.25f, 0, .5f, 1}, {.5f, 0, .75f, 1}, {.75f, 0, 1, 1}}, {{0, 0, 1, .25f}, {0, .25f, 1, .5f}, {0, .5f, 1, .75f}, {0, .75f, 1, 1}}}};
    static float[][] vLayout(List<float[]> regs, int tw, int th, float l, float t, float r, float b, float gap) {
        int n = Math.min(4, regs.size()); float[][] best = new float[n][]; if (n == 0) return best; double bestA = -1; float aw = r - l, ah = b - t;
        for (float[][] cells : VL[n - 1]) for (int big = 0; big < (n == 3 ? 3 : 1); big++) {
            int[] at = new int[n]; for (int i = 0, j = 1; i < n; i++) at[i] = n == 3 ? (i == big ? 0 : j++) : i; // region i -> cell at[i]
            float[][] out = new float[n][]; double area = 0;
            for (int i = 0; i < n; i++) { float[] f = cells[at[i]], g = regs.get(i);
                float cl = l + f[0] * aw + (f[0] > 0 ? gap / 2 : 0), ct = t + f[1] * ah + (f[1] > 0 ? gap / 2 : 0), cr = l + f[2] * aw - (f[2] < 1 ? gap / 2 : 0), cb = t + f[3] * ah - (f[3] < 1 ? gap / 2 : 0);
                float pw = Math.max(1, g[2] * tw), ph = Math.max(1, g[3] * th), k = Math.min((cr - cl) / pw, (cb - ct) / ph), w = pw * k, h = ph * k, x = (cl + cr) / 2 - w / 2, y = (ct + cb) / 2 - h / 2; // max(1): a view being drawn starts 0 x 0 (0/0 = NaN area: no arrangement won, null cells, crash)
                out[i] = new float[]{x, y, x + w, y + h}; area += w * h; }
            if (area > bestA + 1) { bestA = area; best = out; } }
        for (int i = 0; i < n; i++) if (best[i] == null) best[i] = new float[]{l, t, l + 1, t + 1}; // never a null cell
        return best; }

    // the two ring parts as one MP4: video samples copied as they are (no re-encode), the second part's timestamps moved after the first. Returns length in us, -1 on failure
    static long joinClips(String[] srcs, String dst) {
        android.media.MediaMuxer mx = null; long off = 0, last = 0; int track = -1;
        try {
            mx = new android.media.MediaMuxer(dst, 0); java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(4 << 20); android.media.MediaCodec.BufferInfo bi = new android.media.MediaCodec.BufferInfo();
            for (String s0 : srcs) {
                android.media.MediaExtractor ex = new android.media.MediaExtractor(); ex.setDataSource(s0); int t = -1;
                for (int i = 0; i < ex.getTrackCount(); i++) if (String.valueOf(ex.getTrackFormat(i).getString("mime")).startsWith("video/")) t = i;
                if (t < 0) { ex.release(); continue; }
                ex.selectTrack(t); if (track < 0) { track = mx.addTrack(ex.getTrackFormat(t)); mx.start(); }
                long first = -1;
                while (true) { int n = ex.readSampleData(buf, 0); if (n < 0) break; long ts = ex.getSampleTime(); if (first < 0) first = ts;
                    bi.set(0, n, ts - first + off, (ex.getSampleFlags() & 1) != 0 ? 1 : 0); mx.writeSampleData(track, buf, bi); last = bi.presentationTimeUs; ex.advance(); }
                off = last + 16667; ex.release();
            }
            mx.stop(); mx.release(); return track >= 0 ? last : -1;
        } catch (Throwable e) { log("clip join: " + e); try { if (mx != null) mx.release(); } catch (Throwable t) { } new File(dst).delete(); return -1; }
    }
    // ---- per-game gallery for Thor Manager (files named ThorTuner_<Game>_<time> by screenshot() and the clip saver)
    static volatile List<String> galFiles = new ArrayList<>(); static volatile String galFor, galView, galBigFor; static volatile long galAt, galDelArm; static volatile android.graphics.Bitmap galBig;
    static final Map<String, android.graphics.Bitmap> galThumbs = new java.util.concurrent.ConcurrentHashMap<>();
    static void galScan(String pkg) {
        String pre = "ThorTuner_" + appName(pkg).replaceAll("[^A-Za-z0-9]+", "") + "_"; List<File> fs = new ArrayList<>();
        for (String d : new String[]{"/sdcard/Pictures/Screenshots", "/sdcard/Movies"}) { File[] l = new File(d).listFiles(); if (l != null) for (File f : l) { String n = f.getName(); if (n.startsWith(pre) && (n.endsWith(".png") || n.endsWith(".mp4"))) fs.add(f); } }
        File[] gl = new File(shotDir(pkg)).listFiles(); // v5.7: this game's own folder
        if (gl != null) for (File f : gl) { String n = f.getName(); if (n.startsWith("ThorTuner_") && n.endsWith(".png")) fs.add(f); }
        fs.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        List<String> out = new ArrayList<>(); for (File f : fs) out.add(f.getPath()); galFiles = out;
        for (int i = 0; i < Math.min(8, out.size()); i++) { String f = out.get(i); if (!galThumbs.containsKey(f)) { android.graphics.Bitmap b = thumbOf(f, 8); if (b != null) galThumbs.put(f, b); } }
        if (galThumbs.size() > 40) for (String k : new ArrayList<>(galThumbs.keySet())) if (!out.contains(k)) galThumbs.remove(k);
        Dash d = dash; if (d != null) d.kick();
    }
    static android.graphics.Bitmap thumbOf(String f, int ss) {
        try {
            if (f.endsWith(".mp4")) { android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever(); r.setDataSource(f); android.graphics.Bitmap b = r.getFrameAtTime(1000000); r.release();
                if (b == null) return null; android.graphics.Bitmap sm = android.graphics.Bitmap.createScaledBitmap(b, 320, 180, true); b.recycle(); return sm; }
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options(); o.inSampleSize = ss; return android.graphics.BitmapFactory.decodeFile(f, o);
        } catch (Throwable t) { return null; }
    }
    static void galLoad(String f) { new Thread(() -> { android.graphics.Bitmap b = thumbOf(f, 2); galBig = b; galBigFor = f; /* the old one is not recycled: a frame being drawn may still use it */ Dash d = dash; if (d != null) d.kick(); }).start(); }
    static void playClip(String f) { // through MediaStore, so any video player can read it; on the bottom screen
        Matcher m = Pattern.compile("_id=(\\d+)").matcher(sh("content query --uri content://media/external/video/media --projection _id --where \"_data='" + f + "'\""));
        int d = bottomDisplay();
        if (!m.find()) { scan(f); note("Clip is still being added to the library, try again in a moment"); return; }
        String o = sh("am start " + (d > 0 ? "--display " + d + " " : "") + "-a android.intent.action.VIEW -t video/mp4 -d content://media/external/video/media/" + m.group(1));
        if (o.contains("Error") || o.contains("No Activity")) note("No video player found for clips"); else log("playing clip " + f);
    }
    static boolean replayWanted() { return "on".equals(user.getProperty("replay", "off")) && sPkg != null && scrOn && !standby && !paused; }
    static void replayLoop() {
        int k = 0; boolean prevOk = false;
        while (true) try {
            if (!replayWanted()) { if (clipSave) { clipSave = false; note("Instant replay is off: turn it on in Game settings > Capture"); } prevOk = false; Thread.sleep(1000); continue; }
            String f = "/data/local/tmp/tt_rp" + k + ".mp4"; new File(f).delete(); String id = topSf();
            Process pr = Runtime.getRuntime().exec(id.isEmpty() ? new String[]{"screenrecord", "--size", "1280x720", "--bit-rate", "6000000", "--time-limit", "20", f}
                : new String[]{"screenrecord", "--display-id", id, "--size", "1280x720", "--bit-rate", "6000000", "--time-limit", "20", f});
            boolean cut = false;
            while (pr.isAlive()) {
                if (clipSave || !replayWanted()) { sh("pkill -INT -f '[s]creenrecord.*tt_rp" + k + "'"); pr.waitFor(3, java.util.concurrent.TimeUnit.SECONDS); cut = true; break; }
                Thread.sleep(100);
            }
            if (clipSave) {
                clipSave = false; String base = "/sdcard/Movies/ThorTuner_" + stamp(sPkg); int n = 0; sh("mkdir -p /sdcard/Movies");
                String[] parts = prevOk ? new String[]{"/data/local/tmp/tt_rp" + (1 - k) + ".mp4", f} : new String[]{f};
                List<String> ok = new ArrayList<>(); for (String src : parts) if (new File(src).length() >= 1000) ok.add(src);
                long us = ok.isEmpty() ? -1 : joinClips(ok.toArray(new String[0]), base + ".mp4"); // one file (v5.0); parts kept apart only if joining fails
                if (us > 0) { scan(base + ".mp4"); n = 1; lastSaved = "Clip " + new File(base + ".mp4").getName(); }
                else for (String src : ok) { String dst = base + (ok.size() > 1 ? "_" + (n + 1) : "") + ".mp4"; sh("cp " + src + " " + dst); scan(dst); n++; lastSaved = "Clip " + new File(dst).getName(); }
                note(n > 0 ? "Clip saved: Movies/" + new File(base).getName() + (us > 0 ? ".mp4 (" + Math.round(us / 1e6) + " s)" : ".mp4") : "No clip yet, try again in a moment"); log("clip saved, " + n + " file(s)" + (us > 0 ? ", " + us / 1000 + " ms" : "")); prevOk = false;
            } else prevOk = !cut;
            k ^= 1;
        } catch (Throwable t) { log("replay: " + t); try { Thread.sleep(30000); } catch (InterruptedException e) { } }
    }

    // ---- Performance history (v5.6, user: HIGH PRIORITY): every game visit recorded for the app's History page. $D/sessions/<start s>.csv
    // = one row per 2 s "t,fps,worst frame ms,temp C,W,battery %,cpu MHz,gpu MHz" (paused/standby/still seconds skipped), index.tsv = one
    // summary line per visit: id pkg name dur avgfps low1 low01 avgT maxT avgW batt0 batt1 charging hz frames. 1%/0.1% lows come from a
    // frame-time histogram (1 ms buckets) of every presented frame. A session restart in the same game within 20 s (key change, loading
    // dip) continues the same record. Newest 150 visits kept. tt.sh sessions / session <id> serve them to the app.
    static final String SESS_DIR = D + "/sessions"; static final int[] ftHist = new int[251]; static StringBuilder recRows;
    static String recPkg, recName, recKey; static long recId, recT0, recEndAt, recLastFrame, recRowAt, recActiveMs, recWsMs; static int recBatt0, recTMax, recRowFrames, recRowWorst, recHz, recN, recChg;
    static double recFps, recT, recW, recWs;
    static void recBegin(String pkg) {
        if (recPkg != null && recPkg.equals(pkg) && recEndAt > 0) { recEndAt = 0; return; } // same game back within 20 s: one visit
        if (recPkg != null) recFinish();
        recPkg = pkg; recKey = null; recTitle = null; recName = appName(pkg); recId = System.currentTimeMillis() / 1000; recT0 = System.currentTimeMillis(); recEndAt = 0; recLastFrame = 0; recRowAt = recT0; recActiveMs = 0; recWsMs = 0;
        recBatt0 = (int) num(read(BAT + "capacity"), -1); recTMax = 0; recRowFrames = 0; recRowWorst = 0; recHz = curHz; recN = 0; recChg = 0; recFps = recT = recW = recWs = 0; Arrays.fill(ftHist, 0); recRows = new StringBuilder();
    }
    static String recTitle; // the running game's whole name: keys can be cut or a bare title ID
    static void recPause() { if (recPkg != null && recEndAt == 0) recEndAt = System.currentTimeMillis(); }
    static void recTick(long ms) { // every tick of a running session (after sample)
        if (recPkg == null || recEndAt > 0) return;
        if (recKey == null || !recKey.contains("#")) { String k = sKey; if (k != null) recKey = k.replace("#fg", "").replaceAll("#fg\\d.*$", ""); }
        if (recTitle == null && recKey != null && recKey.contains("#") && recPkg.equals(vis[0])) { String t = gameTitle(recPkg); if (!t.equals(recName) && !t.matches("[0-9A-Fa-f]{16}")) recTitle = t.replaceAll("[\\t\\r\\n]", " "); }
        if (paused || standby || still(ms) || !scrOn) { recLastFrame = 0; recRowAt = ms; recRowFrames = 0; recRowWorst = 0; return; } // nothing to judge: no gap counted either
        recFrames(frames);
        if (ms - recRowAt < 2000) return;
        long dt = ms - recRowAt; recRowAt = ms; double fp = recRowFrames * 1000.0 / dt; int tc = temp; double w = Math.max(0, powerNow());
        long cpu = 0, gpu = 0; for (Dom d : doms) { long v = d.gpu ? num(read(KGSL + "gpuclk"), 0) / 1000000 : num(read(CPUF + d.cpus[0] + "/scaling_cur_freq"), 0) / 1000; if (d.gpu) gpu = v; else cpu = Math.max(cpu, v); }
        int bat = (int) num(read(BAT + "capacity"), -1); if (w <= 0) recChg = 1;
        recRows.append((ms - recT0) / 1000).append(',').append(Math.round(fp * 10) / 10.0).append(',').append(recRowWorst).append(',').append(tc).append(',').append(Math.round(w * 100) / 100.0).append(',').append(bat).append(',').append(cpu).append(',').append(gpu).append('\n');
        recFps += fp * dt; recT += tc * dt; recActiveMs += dt; if (w > 0) { recWs += w * dt; recWsMs += dt; } recTMax = Math.max(recTMax, tc); recN++; recRowFrames = 0; recRowWorst = 0;
        if (recN % 150 == 0) recFlush(false); // every 5 min: a crash or reboot loses at most that
    }
    // new presented frames since the last tick. After a start, pause or still picture it begins at the newest one: the list also holds the last
    // ~2 s, already counted or not ours (they made a 60 Hz session read 62 fps)
    static void recFrames(long[] f) {
        if (f == null || f.length == 0) return; long[] t = f.clone(); Arrays.sort(t);
        if (recLastFrame == 0) { recLastFrame = Math.max(0, t[t.length - 1]); return; }
        for (long x : t) if (x > recLastFrame) { int dt = (int) Math.min(250, (x - recLastFrame) / 1_000_000L); ftHist[dt]++; recRowFrames++; recRowWorst = Math.max(recRowWorst, dt); recLastFrame = x; }
    }
    // a 1 ms bucket holds n to n+1 ms: its middle, and never a "low" above the average
    static double lowFps(int ms, double avg) { return ms <= 0 ? 0 : Math.round(Math.min(avg, 1000 / (ms + 0.5)) * 10) / 10.0; }
    static int ftPct(int[] h, double q) { long n = 0; for (int v : h) n += v; if (n == 0) return 0; long k = (long) Math.ceil(n * q), c = 0; for (int i = 0; i < h.length; i++) { c += h[i]; if (c >= k) return Math.max(1, i); } return 250; }
    static String recSummary() { // index.tsv line (no newline)
        long dur = ((recEndAt > 0 ? recEndAt : System.currentTimeMillis()) - recT0) / 1000; double act = Math.max(1, recActiveMs); long frames = 0; for (int v : ftHist) frames += v;
        int p99 = ftPct(ftHist, 0.99), p999 = ftPct(ftHist, 0.999);
        return recId + "\t" + recPkg + "\t" + recName.replace('\t', ' ') + "\t" + dur + "\t" + Math.round(recFps / act * 10) / 10.0 + "\t" + lowFps(p99, recFps / act) + "\t" + lowFps(p999, recFps / act)
            + "\t" + Math.round(recT / act) + "\t" + recTMax + "\t" + (recWsMs > 0 ? Math.round(recWs / recWsMs * 100) / 100.0 : 0) + "\t" + recBatt0 + "\t" + num(read(BAT + "capacity"), -1) + "\t" + recChg + "\t" + recHz + "\t" + frames + "\t" + (recKey == null ? recPkg : recKey).replace('\t', ' ') + "\t" + (recTitle == null ? "" : recTitle);
    }
    static synchronized void recFlush(boolean fin) {
        if (recPkg == null || recRows == null) return;
        try { new File(SESS_DIR).mkdirs();
            try (FileWriter w = new FileWriter(SESS_DIR + "/" + recId + ".csv")) { w.write("t,fps,worst_ms,temp,w,batt,cpu,gpu\n"); w.write(recRows.toString()); }
            File ix = new File(SESS_DIR + "/index.tsv"); List<String> lines = ix.exists() ? new ArrayList<>(java.nio.file.Files.readAllLines(ix.toPath())) : new ArrayList<>();
            lines.removeIf(l -> l.startsWith(recId + "\t")); lines.add(recSummary());
            while (lines.size() > 150) { String old = lines.remove(0); new File(SESS_DIR + "/" + old.split("\t")[0] + ".csv").delete(); }
            try (FileWriter w = new FileWriter(ix)) { for (String l : lines) w.write(l + "\n"); }
        } catch (Throwable t) { log("history: " + t); }
        if (fin) { log("history: " + recName + " " + recSummary().split("\t")[4] + " fps avg, 1% low " + recSummary().split("\t")[5]); recPkg = null; recRows = null; }
    }
    static void recFinish() { if (recPkg == null) return; if (recN < 15) { recPkg = null; recRows = null; return; } recFlush(true); } // under 30 s of play: not a session
    static void recIdle(long ms) { if (recPkg != null && recEndAt > 0 && ms - recEndAt > 20000) recFinish(); }
    // ---- Play time and power per game (gov_learn.prop <pkg>.play_s, .mwh, .dis_s)
    static double sessWh, sessDis;
    static void statsEnd() {
        long dur = (System.currentTimeMillis() - sStart) / 1000; if (dur < 30 || sPkg == null) return;
        learn.setProperty(sPkg + ".play_s", String.valueOf(num(learn.getProperty(sPkg + ".play_s"), 0) + dur));
        learn.setProperty(sPkg + ".mwh", String.valueOf(num(learn.getProperty(sPkg + ".mwh"), 0) + Math.round(sessWh * 1000)));
        learn.setProperty(sPkg + ".dis_s", String.valueOf(num(learn.getProperty(sPkg + ".dis_s"), 0) + Math.round(sessDis)));
        save(learn, D + "/gov_learn.prop");
    }
    static volatile String demoApps = ""; // package names in that file: the Apps page shows only these
    static volatile boolean demo; // `touch /dev/tt_demo` = pictures for the README: no playtime, a neutral clock and date; delete the file to end it
    static Date now() { return demo ? new Date(126, 0, 1, 10, 10) : new Date(); }
    static String played(String pkg) {
        if (pkg == null || demo) return ""; boolean live = pkg.equals(sPkg);
        long s0 = num(learn.getProperty(pkg + ".play_s"), 0) + (live ? (System.currentTimeMillis() - sStart) / 1000 : 0);
        double wh = num(learn.getProperty(pkg + ".mwh"), 0) / 1000.0 + (live ? sessWh : 0), ds = num(learn.getProperty(pkg + ".dis_s"), 0) + (live ? sessDis : 0);
        if (s0 < 60) return "";
        String t = s0 >= 3600 ? s0 / 3600 + "h " + s0 % 3600 / 60 + "m" : s0 / 60 + "m";
        return "Played " + t + (ds >= 300 ? String.format(", avg %.1f W", wh * 3600 / ds) : "");
    }

    // ---- Crosshair (top screen centre, display hardware overlay, touches pass through)
    static volatile View xhView; static WindowManager xhWm; static String xhStyle = "off";
    static void xhairSync() {
        String st = sPkg == null ? "off" : gget(sPkg, "xhair", "off"); boolean want = !"off".equals(st) && scrOn && !standby && sbWins.isEmpty() && !paused;
        final String w = want ? st : "off"; if (w.equals(xhStyle)) return; xhStyle = w;
        ui.post(() -> {
            if (xhView != null) { try { xhWm.removeView(xhView); } catch (Throwable t) { } xhView = null; }
            if ("off".equals(w)) return;
            try { fonts();
                Object[] dw = displayWin(0); WindowManager wm = (WindowManager) dw[1]; final android.graphics.Paint pt = new android.graphics.Paint(); pt.setAntiAlias(true);
                View v = new View((android.content.Context) dw[0]) { protected void onDraw(android.graphics.Canvas c) {
                    float m = getWidth() / 2f;
                    for (int pass = 0; pass < 2; pass++) { pt.setColor(pass == 0 ? 0xC0000000 : 0xFFFFFFFF); float o = pass == 0 ? 2.5f : 0; // dark outline, then white
                        if (w.equals("dot")) c.drawCircle(m, m, 5 + o, pt);
                        else if (w.equals("cross")) { c.drawRect(m - 3 - o, m - 22 - o, m + 3 + o, m - 7 + o, pt); c.drawRect(m - 3 - o, m + 7 - o, m + 3 + o, m + 22 + o, pt); c.drawRect(m - 22 - o, m - 3 - o, m - 7 + o, m + 3 + o, pt); c.drawRect(m + 7 - o, m - 3 - o, m + 22 + o, m + 3 + o, pt); }
                        else { pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(4 + 2 * o); c.drawCircle(m, m, 16, pt); pt.setStyle(android.graphics.Paint.Style.FILL); c.drawCircle(m, m, 3 + o / 2, pt); }
                    } } };
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(64, 64, 2015, 8 | 16 | 256 | 512, -3); lp.gravity = 17; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerCrosshair"); hwAccel(lp);
                wm.addView(v, lp); xhWm = wm; xhView = v;
            } catch (Throwable t) { log("crosshair: " + t); }
        });
    }

    // ---- Speaker sound per game: ThorDsp reads Settings.System thor_dsp_preset (std | bass | voice | night)
    static void audioPreset(String pkg) { String v = pkg == null ? "std" : gget(pkg, "audio", "std"); if (!v.equals(getSys("thor_dsp_preset"))) putSys("thor_dsp_preset", v); }

    // ---- Turbo and gyro aim: the Odin Controller is read (shared, not grabbed) and events are injected as that device.
    // Turbo: while a chosen button is held it is released/pressed again every 40 ms (~12 presses/s), plus a release on letting go.
    // Gyro (experimental): tilt adds to the right stick (Z/RZ), in a joystick event carrying every axis's current value.
    static final int[] TB_EV = {0x130, 0x131, 0x133, 0x134, 0x136, 0x137}, TB_KC = {96, 97, 99, 100, 102, 103}; static final String[] TB_N = {"A", "B", "X", "Y", "L1", "R1"};
    static final boolean[] tbHeld = new boolean[6], tbDown = new boolean[6];
    static final int[] AX_EV = {0x00, 0x01, 0x02, 0x05, 0x09, 0x0a, 0x10, 0x11}, AX_AN = {0, 1, 11, 14, 22, 23, 15, 16}; // evdev -> Android axis (Odin kl)
    static final float[] axV = new float[8]; static volatile boolean l2Down; static int odinId = -1; static Object im;
    static boolean turboOn(int i) { String t = sPkg == null ? "" : gget(sPkg, "turbo", ""); return ("," + t + ",").contains("," + TB_N[i] + ","); }
    static Object inputMgr() throws Exception {
        if (im == null) im = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null);
        if (odinId < 0) for (int id : (int[]) im.getClass().getMethod("getInputDeviceIds").invoke(im)) { Object d = im.getClass().getMethod("getInputDevice", int.class).invoke(im, id); if (d != null && "Odin Controller".equals(d.getClass().getMethod("getName").invoke(d))) odinId = id; }
        return im;
    }
    static void injectKey(int kc, int ev, boolean down) {
        try { long t = android.os.SystemClock.uptimeMillis(); Object m = inputMgr();
            Object e = Class.forName("android.view.KeyEvent").getConstructor(long.class, long.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class)
                .newInstance(t, t, down ? 0 : 1, kc, 0, 0, odinId, ev, 8, 0x501); // FLAG_FROM_SYSTEM; gamepad + keyboard source
            m.getClass().getMethod("injectInputEvent", Class.forName("android.view.InputEvent"), int.class).invoke(m, e, 0);
        } catch (Throwable t) { log("turbo inject: " + (t instanceof InvocationTargetException ? t.getCause() : t)); }
    }
    static Class<?> pcC, ppC;
    static void injectStick(float x, float y) {
        try { Object m = inputMgr(); Class<?> me = Class.forName("android.view.MotionEvent");
            if (pcC == null) { pcC = Class.forName("android.view.MotionEvent$PointerCoords"); ppC = Class.forName("android.view.MotionEvent$PointerProperties"); }
            Object pc = pcC.newInstance(), pp = ppC.newInstance(); ppC.getField("id").setInt(pp, 0); ppC.getField("toolType").setInt(pp, 0);
            java.lang.reflect.Method sa = pcC.getMethod("setAxisValue", int.class, float.class);
            for (int i = 0; i < AX_AN.length; i++) sa.invoke(pc, AX_AN[i], i == 2 ? x : i == 3 ? y : axV[i]);
            Object pa = java.lang.reflect.Array.newInstance(pcC, 1), ra = java.lang.reflect.Array.newInstance(ppC, 1); java.lang.reflect.Array.set(pa, 0, pc); java.lang.reflect.Array.set(ra, 0, pp);
            long t = android.os.SystemClock.uptimeMillis();
            Object e = me.getMethod("obtain", long.class, long.class, int.class, int.class, ra.getClass(), pa.getClass(), int.class, int.class, float.class, float.class, int.class, int.class, int.class, int.class)
                .invoke(null, t, t, 2, 1, ra, pa, 0, 0, 1f, 1f, odinId, 0, 0x01000010, 0); // ACTION_MOVE, SOURCE_JOYSTICK
            m.getClass().getMethod("injectInputEvent", Class.forName("android.view.InputEvent"), int.class).invoke(m, e, 0);
            me.getMethod("recycle").invoke(e);
        } catch (Throwable t) { log("gyro inject: " + (t instanceof InvocationTargetException ? t.getCause() : t)); }
    }
    static volatile boolean padReading;
    static void padLoop() { // started on first use; a blocking read costs nothing while idle
        String node = null; File[] es = new File("/sys/class/input").listFiles();
        if (es != null) for (File e : es) if (e.getName().startsWith("event") && "Odin Controller".equals(String.valueOf(read(e + "/device/name")).trim())) node = e.getName();
        if (node == null) { log("pad: Odin Controller not found"); padReading = false; return; }
        int[][] mm = new int[64][]; Matcher mt = Pattern.compile("([0-9a-f]{4})\\s*: value (-?\\d+), min (-?\\d+), max (-?\\d+)").matcher(sh("getevent -p /dev/input/" + node));
        while (mt.find()) { int c = Integer.parseInt(mt.group(1), 16); if (c < 64) mm[c] = new int[]{Integer.parseInt(mt.group(3)), Integer.parseInt(mt.group(4))}; }
        byte[] ev = new byte[24];
        try (DataInputStream in = new DataInputStream(new FileInputStream("/dev/input/" + node))) {
            while (true) {
                in.readFully(ev);
                int type = (ev[16] & 0xff) | (ev[17] & 0xff) << 8, code = (ev[18] & 0xff) | (ev[19] & 0xff) << 8, value = (ev[20] & 0xff) | (ev[21] & 0xff) << 8 | (ev[22] & 0xff) << 16 | ev[23] << 24;
                if (type == 1) {
                    if (code == 0x138) l2Down = value != 0;
                    for (int i = 0; i < 6; i++) if (TB_EV[i] == code) { boolean was = tbHeld[i]; tbHeld[i] = value != 0; if (was && !tbHeld[i] && tbDown[i]) { injectKey(TB_KC[i], code, false); tbDown[i] = false; } }
                } else if (type == 3) for (int i = 0; i < AX_EV.length; i++) if (AX_EV[i] == code && mm[code] != null) {
                    int lo = mm[code][0], hi = Math.max(1, mm[code][1]); axV[i] = lo < 0 ? Math.max(-1, Math.min(1, value / (float) hi)) : Math.max(0, Math.min(1, value / (float) hi));
                    if (code == 0x0a) l2Down = axV[i] > 0.3f;
                }
            }
        } catch (Throwable t) { log("pad: " + t); } finally { padReading = false; }
    }
    static void turboLoop() {
        boolean phase = false;
        while (true) try {
            Thread.sleep(40); phase = !phase; boolean any = false;
            for (int i = 0; i < 6; i++) if (tbHeld[i] && turboOn(i)) { any = true; boolean d = phase; if (d != tbDown[i]) { injectKey(TB_KC[i], TB_EV[i], d); tbDown[i] = d; } }
            if (!any) Thread.sleep(padReading ? 160 : 960); // no turbo game open: wake once a second, not 5x
        } catch (Throwable t) { try { Thread.sleep(5000); } catch (InterruptedException e) { } }
    }
    static void padStart() { if (padReading) return; padReading = true; new Thread(ThorGov::padLoop, "pad-in").start(); }
    static Object gyroL, sensMgr; static volatile Handler gyroH; static volatile float gyroSens; static volatile boolean gyroL2; static boolean gyroLast;
    static void gyroSync() {
        String g = sPkg == null || paused || standby ? "off" : gget(sPkg, "gyro", "off"); gyroSens = g.equals("low") ? 0.35f : g.equals("med") ? 0.6f : g.equals("high") ? 0.9f : 0;
        gyroL2 = sPkg != null && "1".equals(gget(sPkg, "gyrol2", "0"));
        boolean want = gyroSens > 0 && ctx != null;
        if (sPkg != null && (want || !gget(sPkg, "turbo", "").isEmpty())) padStart();
        try {
            if (want && gyroL == null) {
                if (gyroH == null) { Thread lt = new Thread(() -> { Looper.prepare(); gyroH = new Handler(Looper.myLooper()); Looper.loop(); }, "gyro"); lt.setDaemon(true); lt.start(); for (int i = 0; i < 20 && gyroH == null; i++) Thread.sleep(10); }
                sensMgr = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "sensor");
                Object sen = sensMgr.getClass().getMethod("getDefaultSensor", int.class).invoke(sensMgr, 4); // gyroscope
                Class<?> li = Class.forName("android.hardware.SensorEventListener");
                Object l = java.lang.reflect.Proxy.newProxyInstance(li.getClassLoader(), new Class<?>[]{li}, (px, mth, args) -> {
                    if (mth.getName().equals("onSensorChanged")) gyroEvent((float[]) args[0].getClass().getField("values").get(args[0]));
                    return null; });
                sensMgr.getClass().getMethod("registerListener", li, Class.forName("android.hardware.Sensor"), int.class, Class.forName("android.os.Handler")).invoke(sensMgr, l, sen, 1, gyroH);
                gyroL = l; log("gyro aim on (" + g + (gyroL2 ? ", while L2 held" : "") + ")");
            } else if (!want && gyroL != null) {
                sensMgr.getClass().getMethod("unregisterListener", Class.forName("android.hardware.SensorEventListener")).invoke(sensMgr, gyroL); gyroL = null;
                if (gyroLast) { injectStick(axV[2], axV[3]); gyroLast = false; } log("gyro aim off");
            }
        } catch (Throwable t) { log("gyro: " + (t instanceof InvocationTargetException ? t.getCause() : t)); gyroL = null; }
    }
    static float[] gyroStick(float[] v, float sens, float rx, float ry) { // rad/s -> right stick: yaw = device y, pitch = device x, small deadzone
        float yaw = Math.abs(v[1]) < 0.03f ? 0 : v[1], pit = Math.abs(v[0]) < 0.03f ? 0 : v[0];
        return new float[]{Math.max(-1, Math.min(1, rx - yaw * sens)), Math.max(-1, Math.min(1, ry - pit * sens)), yaw != 0 || pit != 0 ? 1 : 0};
    }
    static void gyroEvent(float[] v) {
        if (gyroSens <= 0 || gyroL2 && !l2Down) { if (gyroLast) { injectStick(axV[2], axV[3]); gyroLast = false; } return; }
        float[] o = gyroStick(v, gyroSens, axV[2], axV[3]);
        if (o[2] == 0 && !gyroLast) return;
        injectStick(o[0], o[1]); gyroLast = o[2] != 0;
    }

    // ---------------- fan
    static long fanWritten = -1; static boolean fanOwned; static double fanDuty = -1, tSmooth = -1, upTemp; static long fanAt;
    // Thor Manager fan slider (user 2026-12-11): gov_user.prop <pkg>.fan (in a game) or fan (no game) = auto | 0-100 %.
    // Manual still goes full speed near the heat limit (limit-3): the slider can't cook the Thor.
    static volatile int reqFan = -3; // -3 none, -1 Automatic, 0-100 manual
    static int fanMan() { String v = sPkg != null ? user.getProperty(sPkg + ".fan") : null; if (v == null) v = user.getProperty("fan", "auto"); return (int) Math.max(-1, Math.min(100, num(v, -1))); }
    static int fanDutyOf(int pct) { return pct <= 0 ? 0 : (int) Math.round(FAN_MIN + (FAN_MAX - FAN_MIN) * (pct - 1) / 99.0); } // 1 % = slowest spin, 0 = off
    static int fanPctOf(long duty) { return duty <= 0 ? 0 : (int) Math.max(1, Math.min(100, Math.round(1 + (duty - FAN_MIN) * 99.0 / (FAN_MAX - FAN_MIN)))); }
    static int fanWant(double t, boolean screen, int limit) {
        String p = cfg.getOrDefault("fan_profile", "quiet");
        int lo = p.equals("cool") ? 45 : p.equals("balanced") ? 50 : 55, hi = p.equals("cool") ? 72 : p.equals("balanced") ? 78 : 82;
        hi = Math.min(hi, limit - 3);
        if (t >= hi) return FAN_MAX;
        if (t < lo) return !screen && t < 45 ? 0 : FAN_MIN;
        return (int) (FAN_MIN + (t - lo) / (hi - lo) * (FAN_MAX - FAN_MIN));
    }
    static void fan(long ms, boolean screen, int limit) {
        int man = fanMan();
        if ((man >= 0) != (fanManLast >= 0)) fanDuty = -1; // manual <-> automatic: start from the new mode's duty now
        fanManLast = man;
        if (!on("gov_fan") && man < 0) { if (fanOwned || fanSmart) releaseFan(); return; }
        if (sysClocks() && !sysHot && man < 0) { // DroidDeck/Eden: Odin's Smart fan (mode 4); base_fan kept for the retake
            if (!fanSmart) { putSys("fan_mode", "4"); fanOwned = false; fanSmart = true; fanDuty = fanWritten = -1; log(sPkg + " fan: Odin Smart"); }
            return;
        }
        fanSmart = false;
        if (!fanOwned) {
            if (state.getProperty("base_fan") == null) { state.setProperty("base_fan", getSys("fan_mode")); save(state, D + "/gov.state"); }
            putSys("fan_mode", "6"); fanOwned = true; fanDuty = fanWritten = -1; // Custom: Odin's smart-curve loop stops
        }
        if (limit != fanLim) { fanLim = limit; fanDuty = -1; } // a changed limit voids the ramp-down reference (upTemp): restart the curve
        double dt = fanAt == 0 ? 1 : (ms - fanAt) / 1000.0; fanAt = ms;
        tSmooth = tSmooth < 0 ? temp : tSmooth + 0.35 * (temp - tSmooth);
        int want = man >= 0 ? fanDutyOf(man) : fanWant(tSmooth, screen, limit);
        if (temp >= limit - (man >= 0 ? 3 : sPkg != null ? 6 : 3)) want = FAN_MAX; // auto in a game: full from 74 C so the clocks needn't come down at 78
        // lid shut (sleep saver ran): the PWM keeps its last duty through suspend, measured ~50 mA at 4000 = most of the
        // suspended drain; a suspended SoC makes no heat, so off unless still near the limit
        boolean sleepOff = slept && !screen && temp < limit - 10;
        if (sleepOff) want = 0;
        double d;
        if (sleepOff) { d = 0; upTemp = tSmooth; }
        else if (fanDuty < 0 || want >= fanDuty || man >= 0) { d = want; upTemp = tSmooth; } // manual: straight to the slider
        else if (tSmooth < upTemp - 2) d = Math.max(want, fanDuty - 1500 * dt); // slow ramp down: no audible pumping
        else d = fanDuty;
        // fanDuty follows the ramp every tick (a 250 ms tick moves it only 375, below the write step: it must accumulate);
        // the hardware is written only when it is 500 off what we last wrote, or someone else changed it
        long rb = num(read(FAN + "duty"), -1);
        boolean other = fanWritten >= 0 && Math.abs(rb - fanWritten) > 600;
        fanDuty = d;
        if (fanWritten < 0 || Math.abs(Math.round(d) - fanWritten) >= 500 || other || (d == 0) != (fanWritten == 0)) {
            if (other && ms - fanFixAt > 10000) { putSys("fan_mode", "6"); fanFixAt = ms; } // someone switched the Odin fan mode
            write(FAN + "state", d > 0 ? 1 : 0); write(FAN + "duty", Math.round(d));
            fanWritten = Math.round(d);
        }
    }
    static long fanFixAt; static int fanLim, fanManLast = -1; static boolean fanSmart;
    static void releaseFan() {
        String b = state.getProperty("base_fan", "4");
        putSys("fan_mode", b.matches("[0-9]+") ? b : "4");
        state.remove("base_fan"); save(state, D + "/gov.state"); fanOwned = fanSmart = false; fanDuty = fanWritten = -1;
    }

    // ---------------- take / release the clocks
    static boolean clocksOwned, odinHigh; // odinHigh: clocks handed to Odin's High mode for a "System" clocks game
    // Clocks are ours only while a game needs them: a session, a game on screen (launch boost, its menus before frames count), the standby face
    // and screen-off sleep (both lowest clocks by choice). Any other app, home and a launcher's menus run on Android's own clocks and Odin mode
    // (user 2026-12-18). Held 3 s past the last need: switching between a game and Thor Manager / its own menus doesn't flip the clocks.
    static long ownAt;
    static boolean ownWanted(long ms, boolean screen) {
        boolean w = sPkg != null || boosting() || standby || slept || !screen && on("gov_sleep") || screen && (gameLike(vis[0]) || gameLike(vis[1]));
        if (w || ownAt == 0) ownAt = ms; // first tick after start: keep what the last run left until vis is known
        return w || ms - ownAt <= 3000;
    }
    static void takeClocks() {
        if (state.getProperty("base_perf") == null) { state.setProperty("base_perf", getSys("performance_mode")); state.setProperty("ddr", String.valueOf(num(read(DDR), 0))); save(state, D + "/gov.state"); }
        putSys("performance_mode", "0"); sh("setprop persist.vendor.debug.mode 0"); // Odin tile shows Standard; floors are ours
        write(DDR, 547000); // Max/boot pins the DDR memlat floor at 4224000; let memlat scale it
        clocksOwned = true; odinHigh = false; markDirty(); applyCaps(true);
    }
    static void releaseClocks() { releaseClocks(null); }
    // mode null: back to the user's own Odin mode; else that mode for this game only (base_perf kept for the next take)
    static void releaseClocks(String mode) {
        ddrLvl = 0;
        for (Dom d : doms) { d.cap = d.top; d.tceil = d.top; d.park = 0; }
        markDirty(); applyCaps(true);
        String b = mode != null ? mode : state.getProperty("base_perf", "0"); if (!b.matches("\\d")) b = "0";
        putSys("performance_mode", b); sh("setprop persist.vendor.debug.mode " + b); // pservice re-applies its floors
        long ddr = num(state.getProperty("ddr", "0"), 0); if (ddr > 0) write(DDR, ddr);
        clocksOwned = false; odinHigh = mode != null; if (odinHigh) { log(sPkg + " clocks: Odin High (system)"); return; }
        state.remove("base_perf"); state.remove("ddr"); save(state, D + "/gov.state");
    }
    // standby with a game running: lowest step + max park, the game's own caps put back on wake (no learning meanwhile)
    static int[] sbCaps;
    // ---- launch boost (user 2026-12-11; apps again + GPU/memory + real 'loaded' 2026-12-18): an app or game opening runs at full clocks
    // (limits at the top, cores unparked; minimums and the memory floor at the top too for the first moments) until it has loaded, then its normal behaviour:
    // a game gets its own settings (Auto / Max / System / Cool / power limit), any other app goes back to Android's clocks.
    // Launch = a task not seen before on top, a launcher's next game, or the app's process started < 10 s ago (switching back to an
    // app that is already open isn't one). Loaded = storage reads under 8 MB/s and, for a game, its frames steady (>= 20 fps, all within
    // 10% of each other) or no CPU core busy, held as long as steadyMs() says (apps: CPU calm 1.5 s). At most 90 s for a game, 45 s for a
    // launcher's front end, 15 s for an app; heat: see boostHeat.
    static long boostUntil, boostAt, boostOkAt; static String boostFor, lastTopApp; static int[] lbCaps; static boolean boostSeen, boostGame;
    static int bfLo, bfHi; static double bMbs, bCu;
    static final LinkedHashSet<Integer> seenTask = new LinkedHashSet<>();
    // v6.1 heat: near the limit the boost gives clocks back step by step (from limit-6 one cut a second, returned under limit-10) and stops
    // holding minimums; it used to end for good after 0-6 s (11 of 81 launches in the log). It only ends 1 C under the limit.
    // Battery at 15% or less and not charging: full clocks allowed, but never held up by a minimum.
    // Minimums are only held for the first 2.5 s of a launch, after that the clocks are open to the top and Android raises them where there is work.
    // Measured 2026-12-26: holding them all the way loaded nothing faster (Megabonk, Settings, Dolphin) but drew 0.6 W more, 1-2 C warmer.
    static final int HOLD_MS = 2500; static boolean lbHold;
    static final int CUTS = 5; static int lbCut; static long lbCutAt; static boolean lbLow; static int[] lbCeil, lbHeat; // lbHeat: the game's learned heat ceilings, waiting for the end of loading
    static int lbCutOf(Dom d) { return (d.top * lbCut + 9) / 10; } // a cut = 10% of the clock table, 50% at most
    static boolean lbPin() { return lbHold && lbCut == 0 && !lbLow; }
    static void boostHeat(long ms, int limit) {
        if (lbHold && ms - boostAt >= HOLD_MS) { lbHold = false; markDirty(); }
        if (temp >= limit - 6) { if (lbCut < CUTS && ms - lbCutAt >= 1000) { lbCut++; lbCutAt = ms; markDirty(); } }
        else if (lbCut > 0 && temp < limit - 10 && ms - lbCutAt >= 3000) { lbCut--; lbCutAt = ms; markDirty(); }
    }
    static void boostStart(long ms, String pkg, boolean game, boolean inGame, long len) {
        boostGame = game; boostIn = inGame; boostAt = ms; boostUntil = ms + len; boostFor = pkg; lbHold = !inGame; boostOkAt = 0; bfLo = bfHi = 0; lbCut = 0; lbCutAt = 0; if (!inGame) dkSec = -1;
        String st = read(BAT + "status"); lbLow = st != null && st.trim().startsWith("Discharging") && num(read(BAT + "capacity"), 100) <= 15;
        if (lbCeil == null) { lbCeil = new int[doms.size()]; for (int i = 0; i < lbCeil.length; i++) lbCeil[i] = doms.get(i).tceil; }
        markDirty();
    }
    // system prompts over an app (permission, install, "open with", the shade) aren't launches, and don't end the one under them
    static boolean sysDialog(String p) { return p != null && (p.equals("android") || p.equals("com.android.systemui") || p.endsWith(".permissioncontroller") || p.endsWith("packageinstaller") || p.equals("com.android.intentresolver")); }
    // ---- v6.1 loading inside a running game (levels, saves, fast travel). Looked at once a second. It counts as loading when the picture is
    // still or under 60% of the frame target while storage reads >= 20 MB/s, or (unpacking, shaders) while a CPU core is >= 85% busy 2 s in a
    // row under half the target. A slow scene looks the same as the second kind: if that one is back within 20 s of the last, it is off for 5 min
    // and the normal rules (which raise clocks for lag) handle it. 30 s at most, 5 s apart, and a budget of 90 s that refills 9 s a minute.
    static boolean boostIn, ldByCpu; static int ldCpuN; static double ldBudget = 90; static long ldAt, ldEndAt, ldCpuEndAt, ldCpuBlock, ldSnapAt; static int[] ldSnap; static String ldFor;
    static boolean ldDisk(double mbs, int f, int tgt, boolean still) { return mbs >= 20 && (still || f < tgt * 0.6); }
    static boolean ldCpu(double cu, int f, int tgt, boolean still) { return cu >= 0.85 && (still || f < tgt * 0.5); }
    static void loadTick(long ms, int limit) {
        if (!sPkg.equals(ldFor)) { ldFor = sPkg; ldSnap = null; ldCpuN = 0; ldCpuBlock = ldCpuEndAt = 0; ldAt = ms; }
        if (ms - ldAt < 1000) return;
        ldBudget = Math.min(90, ldBudget + (ms - ldAt) * 0.00015); ldAt = ms;
        double cu = 0; for (Dom d : doms) if (!d.gpu) cu = Math.max(cu, d.util);
        loadLook(ms, limit, testMbs >= 0 ? testMbs : diskTick(ms), cu, still(ms));
    }
    static double testMbs = -1;
    static void loadLook(long ms, int limit, double mbs, double cu, boolean still) {
        boolean disk = ldDisk(mbs, fps, target, still), cpu = ms >= ldCpuBlock && ldCpu(cu, fps, target, still);
        ldCpuN = cpu ? ldCpuN + 1 : 0;
        if (!disk && ldCpuN < 2) { // playing: remember these clocks and floors, a loading hitch that raises them a moment before it is recognised is undone
            if (!still && fps >= target * 0.8) { if (ldSnap == null) ldSnap = new int[doms.size() * 4]; for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); ldSnap[4 * i] = d.cap; ldSnap[4 * i + 1] = d.park; ldSnap[4 * i + 2] = d.floorLvl; ldSnap[4 * i + 3] = d.failLvl; } ldSnapAt = ms; }
            return; }
        if (ms - ldEndAt < 5000 || ldBudget < 5 || temp >= limit - 4) return;
        if (!disk && ldCpuEndAt > 0 && ms - ldCpuEndAt < 20000) { ldCpuBlock = ms + 300000; ldCpuN = 0; log(sPkg + " slow scene, not loading: normal clock rules for 5 min"); return; }
        ldByCpu = !disk; ldCpuN = 0;
        if (ldSnap != null && ms - ldSnapAt < 5000) for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); d.cap = Math.min(d.top, ldSnap[4 * i]); d.park = ldSnap[4 * i + 1]; d.floorLvl = ldSnap[4 * i + 2]; d.failLvl = ldSnap[4 * i + 3]; }
        ldSnap = null; boostStart(ms, sPkg, true, true, (long) (Math.min(30, ldBudget) * 1000));
        log(sPkg + " loading in game: full clocks (storage " + Math.round(mbs) + " MB/s, busiest core " + Math.round(cu * 100) + "%, " + (still ? "still picture" : fps + "/" + target + " fps") + ")");
    }
    static boolean boosting() { return boostUntil > 0; }
    static void boostTick(long ms, String top, int limit) {
        String tk = top == null ? null : launcher(top) && topGame != null ? top + "#" + topGame : top; // a launcher's game starting = a launch too (DroidDeck: same app, new game)
        boolean first = !boostSeen; boostSeen = true; // daemon (re)start: what is on screen already loaded, no boost
        int task = topTaskId; boolean newTask = tk != null && task >= 0 && seenTask.add(task);
        if (seenTask.size() > 64) { Iterator<Integer> it = seenTask.iterator(); it.next(); it.remove(); }
        boolean dlg = sysDialog(top), changed = tk != null && !tk.equals(lastTopApp);
        if (!first && !dlg && (newTask || changed) && !isHome(top) && !top.equals("dev.claude.thortuner") && !hands.contains(top) && on("launch_boost")
            && (newTask || launcher(top) && topGame != null || procAge(top) < 10000)) {
            if (lbCaps != null && !top.equals(sPkg)) boostRestore(); // the previous game's session keeps its own caps
            boolean gl = gameLike(top); boostStart(ms, top, gl, false, gl ? 90000 : launcher(top) ? 45000 : 15000);
            log("launch boost: " + tk + " loading at full clocks");
        }
        if (changed) topAt = ms;
        if (!dlg) lastTopApp = tk;
        if (!boosting()) return;
        boostHeat(ms, limit);
        double mbs = diskTick(ms), cu = 0; for (Dom d : doms) if (!d.gpu) cu = Math.max(cu, d.util);
        boolean frames = boostGame && sPkg != null && sPkg.equals(boostFor) && fps >= 20, calm = cu < 0.4; bMbs = mbs; bCu = cu;
        if (frames) { bfLo = bfHi == 0 ? fps : Math.min(bfLo, fps); bfHi = Math.max(bfHi, fps); if (bfLo < bfHi * 0.9) { bfLo = bfHi = fps; boostOkAt = 0; } } // a jump or drop: the steady time starts again
        boolean done = mbs < 8 && (calm || frames); // still reading from storage = still loading, whatever the fps
        if (!done) { boostOkAt = 0; bfLo = bfHi = 0; } else if (boostOkAt == 0) boostOkAt = ms;
        boolean loaded = boostOkAt > 0 && ms - boostOkAt >= (boostGame && !boostIn ? steadyMs(fps, sPkg != null && sPkg.equals(boostFor) ? learnedBase(sKey) : 0, target) : 1500) && ms - boostAt >= (boostGame && !boostIn ? 4000 : 1500);
        boolean left = !boostFor.equals(top) && !boostFor.equals(vis[1]) && !dlg;
        if (ms >= boostUntil || loaded || temp >= limit - 1 || standby || left) boostEnd(loaded ? "loaded" : ms >= boostUntil ? "time" : temp >= limit - 1 ? "heat" : standby ? "standby" : "left");
    }
    // how long a starting game must be steady to count as loaded. Many loading screens run at a steady half rate (Megabonk: 30 fps for 28 s, then
    // 60; it was taken as loaded after 3 s): under the fps this game is known for = 20 s; unknown and under 60% of the target, or no picture yet = 8 s
    static long steadyMs(int f, int base, int tgt) { return base > 0 ? (f < Math.min(base, tgt) * 0.8 ? 20000 : 3000) : f < tgt * 0.6 ? 8000 : 3000; }
    static long procAge(String pkg) { // ms since the app's main process started (/proc/<pid>/stat starttime, 100 ticks/s); none = just starting
        String ps = pidsOf(pkg); if (ps.isEmpty()) return 0; long st = Long.MAX_VALUE;
        for (String x : ps.split(" ")) { String s = read("/proc/" + x + "/stat"); if (s == null) continue; int r = s.lastIndexOf(')'); if (r < 0) continue;
            String[] f = s.substring(r + 2).split(" "); if (f.length > 19) st = Math.min(st, num(f[19], Long.MAX_VALUE)); } // field 22 = index 19 after the comm
        String up = read("/proc/uptime"); if (st == Long.MAX_VALUE || up == null) return Long.MAX_VALUE;
        try { return (long) (Double.parseDouble(up.trim().split(" ")[0]) * 1000) - st * 10; } catch (Exception e) { return Long.MAX_VALUE; }
    }
    // storage reads in MB/s over >= 1 s, from the kernel's page-in counter (internal storage and SD card, zram not included). /proc/diskstats was
    // used until 6.1 and never worked: read() returns one line only, and this kernel has the disks' own counters off (queue/iostats 0)
    static long dkSec = -1, dkAt; static double dkMBs;
    static double diskTick(long ms) {
        if (dkSec >= 0 && ms - dkAt < 1000) return dkMBs;
        long sec = pagedIn(grepLine("/proc/vmstat", "pgpgin ")); if (sec < 0) return dkMBs = 0;
        dkMBs = dkSec < 0 ? 99 : (sec - dkSec) * 512.0 / 1e6 / ((ms - dkAt) / 1000.0); // first look: no rate yet, count as reading
        dkSec = sec; dkAt = ms; return dkMBs;
    }
    static long pagedIn(String kb) { long k = kb == null ? -1 : num(kb, -1); return k < 0 ? -1 : k * 2; } // KB to 512 byte sectors
    static void boostCaps() { // in a session: every cap at the top while loading, saved to go back to
        if (lbCaps == null) { lbCaps = new int[doms.size() * 2]; for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); lbCaps[2 * i] = d.cap; lbCaps[2 * i + 1] = d.park; } }
        boolean ch = false; for (Dom d : doms) if (d.cap != d.top || d.park != 0) { d.cap = d.top; d.park = 0; ch = true; }
        if (ch) markDirty();
    }
    static void boostRestore() {
        if (lbCaps == null) return;
        for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); d.cap = lbCaps[2 * i]; d.park = lbCaps[2 * i + 1]; }
        lbCaps = null; good = 0; holdUntil = System.currentTimeMillis() + 3000; markDirty();
    }
    static void boostEnd(String why) {
        boolean was = boosting(), in = boostIn; int cut = lbCut; long ms = testMs > 0 ? testMs : System.currentTimeMillis(), dur = ms - boostAt;
        boostUntil = 0; boostOkAt = 0; boostIn = false; lbCut = 0; lbLow = false; boostRestore();
        if (lbCeil != null) { for (int i = 0; i < lbCeil.length; i++) if (temp < tLimit - 6) doms.get(i).tceil = Math.max(doms.get(i).tceil, lbCeil[i]); lbCeil = null; } // heat ceilings lowered for loading aren't the game's
        if (lbHeat != null) { if (sPkg != null && sPkg.equals(boostFor)) for (int i = 0; i < lbHeat.length; i++) doms.get(i).tceil = Math.min(doms.get(i).tceil, lbHeat[i]); lbHeat = null; }
        markDirty();
        if (was && in) { ldEndAt = ms; if (ldByCpu) ldCpuEndAt = ms; ldBudget = Math.max(0, ldBudget - dur / 1000.0); govQuietUntil = Math.max(govQuietUntil, ms + 1000); } // its last hitches aren't lag
        if (was && boostGame && why.equals("loaded") && dur >= 3000) osd('d', "Loaded in " + String.format(Locale.US, "%.1f", dur / 1000.0) + " s: automatic clocks again");
        if (was && boostFor != null) log((in ? boostFor + " in-game loading done (" : "launch boost off (") + why + ", " + String.format(Locale.US, "%.1f", dur / 1000.0) + " s; storage " + Math.round(bMbs) + " MB/s, busiest core " + Math.round(bCu * 100) + "%, " + fps + " fps" + (cut > 0 ? ", eased " + cut * 10 + "% for heat" : "") + "): " + (boostGame ? "game settings" : "Android clocks"));
    }
    static void standbyCaps() {
        if (sbCaps != null) return;
        sbCaps = new int[doms.size() * 2];
        for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); sbCaps[2 * i] = d.cap; sbCaps[2 * i + 1] = d.park; d.cap = 0; d.park = d.maxPark; }
        markDirty(); log("standby: lowest clocks");
    }
    static void standbyRestore() {
        for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); d.cap = sbCaps[2 * i]; d.park = sbCaps[2 * i + 1]; }
        sbCaps = null; markDirty(); log("standby off: clocks back");
    }
    static void sleepCaps(boolean jobRunning) {
        for (Dom d : doms) { d.cap = d.top; d.park = 0; }
        if (on("gov_sleep") && !jobRunning) for (Dom d : doms) { d.cap = 0; d.park = d.maxPark; } // lowest step of every domain
        markDirty();
    }

    // ---------------- bottom screen blank
    static Handler ui; static Object ctx; static View blankView; static WindowManager blankWm;
    // Thor Keys (bottom-screen keyboard in Thor Tuner) is an app overlay, below Thor Manager's window: hide ours while it is up.
    // Its files/kb_up exists while shown; inotify, no polling (the dir appears once the keyboard has run).
    static volatile boolean kbUp; static android.os.FileObserver kbObs; static final File KB_DIR = new File("/data/user/0/dev.claude.thortuner/files");
    static void kbWatch() {
        if (!KB_DIR.isDirectory()) return;
        kbObs = new android.os.FileObserver(KB_DIR.getPath(), 256 | 512 | 64 | 128) { // CREATE DELETE MOVED_FROM MOVED_TO
            public void onEvent(int ev, String p) { if ("kb_up".equals(p)) kbSet(new File(KB_DIR, "kb_up").exists()); } };
        kbObs.startWatching(); kbSet(new File(KB_DIR, "kb_up").exists());
    }
    static void kbSet(boolean up) {
        if (up == kbUp) return; kbUp = up; log(up ? "keyboard up: Thor Manager hidden" : "keyboard down");
        ui.post(() -> { int v = up ? 4 : 0; Deck.kb(up); Dash d = dash; if (d != null) d.setVisibility(v); if (blankView != null) blankView.setVisibility(v); });
    }
    static volatile String blankFor; static final Set<String> recovered = new HashSet<>();
    static long blankSince; static String bottomState = "on";
    // Bottom blank = Thor Tuner's BlankActivity opened on the bottom display: being an opaque activity it makes Android
    // STOP Cocoon's bottom-screen activity (an overlay left Cocoon rendering underneath, ~60% of a big core).
    // The old overlay window is only the fallback if the activity does not appear.
    static final String BLANK_PKG = "dev.claude.thortuner";
    static volatile boolean blankIsActivity; static volatile long blankShownAt;
    // the bottom display's context, window manager and size: {dctx, wm, w, h}; null = no second display
    static Object[] bottomWin() throws Exception { int id = bottomDisplay(); return id < 0 ? null : displayWin(id); }
    static Object[] displayWin(int id) throws Exception {
        Object dm = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "display");
        Object disp = dm.getClass().getMethod("getDisplay", int.class).invoke(dm, id);
        Object pt = Class.forName("android.graphics.Point").newInstance();
        disp.getClass().getMethod("getRealSize", pt.getClass()).invoke(disp, pt);
        Object dctx = ctx.getClass().getMethod("createDisplayContext", Class.forName("android.view.Display")).invoke(ctx, disp);
        return new Object[]{dctx, dctx.getClass().getMethod("getSystemService", String.class).invoke(dctx, "window"), pt.getClass().getField("x").getInt(pt), pt.getClass().getField("y").getInt(pt)};
    }
    static int bottomDisplay() {
        try {
            Object dm = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "display");
            for (Object d : (Object[]) dm.getClass().getMethod("getDisplays").invoke(dm)) { int id = (Integer) d.getClass().getMethod("getDisplayId").invoke(d); if (id != 0 && id != Deck.vd) return id; }
        } catch (Throwable t) { }
        return -1;
    }
    // Android 13 bug (InputDispatcher "Cannot find focused window for Pointer Capture", crash 2026-12-25): starting or removing an activity on
    // the bottom display makes that display the focused one before any window there can take focus. A game that turns on mouse capture in
    // that gap (DroidDeck while Megabonk loads) aborts system_server: the whole Thor restarts. So a see-through 1 px window holds the bottom
    // display's focus over every change and there is never a gap. It goes again once focus settled: a game's own bottom window must get keys.
    static View guardV; static int guardDisp; static WindowManager guardWm; static volatile long guardUntil; static Object inputSvc;
    static final Runnable guardOff = new Runnable() { public void run() {
        long left = guardUntil - System.currentTimeMillis(); if (left > 0) { ui.postDelayed(this, Math.min(left, 150)); return; } // in short steps: guardUntil is brought forward once the focus settled (it slept the whole 8 s: no keyboard on the bottom screen that long)
        View v = guardV; guardV = null; if (v != null) try { guardWm.removeView(v); } catch (Throwable t) { }
    } };
    // the display has a window that can take focus (dumpsys input, FocusedWindows section)
    static boolean hasFocusWindow(String input, int disp) {
        int a = input.indexOf("FocusedWindows:"); if (a < 0) return false; int b = input.indexOf("FocusRequests:", a);
        return input.substring(a, b < 0 ? input.length() : b).contains("displayId=" + disp + ",");
    }
    static boolean guardFocused(String input) { int a = input.indexOf("FocusedWindows:"), g = input.indexOf("ThorTunerFocus", Math.max(a, 0)), b = input.indexOf("FocusRequests:", Math.max(a, 0)); return a >= 0 && g > a && (b < 0 || g < b); }
    /** Holds the bottom display's focus for ms. From a worker thread it returns once the window really has it; false = no guard, change nothing. */
    static boolean focusGuard(int disp, long ms) {
        guardUntil = Math.max(guardUntil, System.currentTimeMillis() + ms);
        Runnable add = () -> {
            ui.removeCallbacks(guardOff); ui.postDelayed(guardOff, 50); // it re-posts itself until guardUntil
            if (guardV != null) { if (guardDisp == disp) return; try { guardWm.removeView(guardV); } catch (Throwable t) { } guardV = null; } // it holds one display at a time
            try {
                Object[] bw = displayWin(disp); View v = new View((android.content.Context) bw[0]) { @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) { volKey(e); return true; } }; // other keys: nothing to do here
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1, 2024, 16 | 32 | 256 | 512 | 0x20000, -3); // focusable, no touches, never a keyboard target
                lp.gravity = 48 | 3; lp.setTitle("ThorTunerFocus"); guardWm = (WindowManager) bw[1]; guardWm.addView(v, lp); guardV = v; guardDisp = disp;
            } catch (Throwable t) { log("focus guard failed: " + t); }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) { add.run(); return guardV != null; }
        ui.post(add);
        for (int i = 0; i < 25; i++) {
            try { Thread.sleep(40); if (inputSvc == null) inputSvc = svc("input"); if (guardFocused(dump(inputSvc))) return true; } catch (Throwable t) { return false; }
        }
        log("focus guard: the bottom display did not take it"); return false;
    }
    static void showBlankAsync(boolean refocus) {
        new Thread(() -> {
            int d = bottomDisplay();
            if (d > 0 && !focusGuard(d, 8000)) d = -1; // no guard, no activity start: the overlay below changes no focus
            if (d > 0) {
                sh("am start --display " + d + " --activity-no-animation -n " + BLANK_PKG + "/.BlankActivity");
                for (int i = 0; i < 15; i++) {
                    try { Thread.sleep(200); } catch (InterruptedException e) { return; }
                    if (BLANK_PKG.equals(visibleTop()[1])) {
                        if (blankFor == null && !dashOn) { removeBlankTask(); log("the black screen came too late: removed"); return; } // the app was left while it started: it stayed on the bottom screen for good
                        blankShownAt = System.currentTimeMillis(); blankIsActivity = true;
                        // starting it made the bottom display the focused one (its window can't take focus): gamepad keys would go nowhere
                        if (refocus) refocusGame(); else try { Thread.sleep(700); } catch (InterruptedException e) { }
                        guardUntil = System.currentTimeMillis() + 700; // the blank activity resumes late: focus may move once more
                        return;
                    }
                }
                String f = blankFor;
                if (f != null && usesBottom(f)) { blankFor = null; blankFailAt = System.currentTimeMillis(); log("bottom blank activity did not show under " + f); return; } // an overlay would cover the game's bottom screen
                log("bottom blank activity did not show: overlay fallback");
            }
            if (blankFor != null) ui.post(ThorGov::showBlank);
        }, "blank").start();
    }
    // the blank activity resumes a moment after it becomes visible and takes display focus then: retry until display 0 has it
    static void refocusGame() {
        if (paused || pauseBusy) return; // the pause screen keeps the focus: a frozen game given input would ANR
        for (int i = 0; i < 6; i++) {
            guardUntil = Math.max(guardUntil, System.currentTimeMillis() + 2000);
            if (dump(wms, "windows").contains("mTopFocusedDisplayId=0")) { if (i > 0) log("refocused game task " + topTaskId); return; }
            // as recents does: brings the game's task (and its display) back to the top, so display 0 is focused again
            try { Thread.sleep(300); atm.getClass().getMethod("startActivityFromRecents", int.class, Class.forName("android.os.Bundle")).invoke(atm, topTaskId, null); } catch (Throwable t) { log("refocus failed " + t); return; }
        }
        log("refocus: bottom display kept focus (task " + topTaskId + ")");
    }
    static void removeBlankTask() {
        try {
            if (getTasksM == null) visibleTop();
            for (Object t : (List<?>) getTasksM.invoke(atm, getTasksA)) {
                Class<?> c = t.getClass(); Object comp = c.getField("topActivity").get(t);
                if (comp != null && BLANK_PKG.equals(comp.getClass().getMethod("getPackageName").invoke(comp)) && c.getField("displayId").getInt(t) != 0
                    && (focusGuard(c.getField("displayId").getInt(t), 1500) || true)) // the launcher under it needs a moment before it can take focus
                    atm.getClass().getMethod("removeTask", int.class).invoke(atm, c.getField("taskId").getInt(t));
            }
        } catch (Throwable t) { log("blank remove failed " + t); }
    }
    static final Pattern DISP_ID = Pattern.compile("mDisplayId=(\\d+)");
    static boolean usesOtherDisplay(String pkg) { // a Presentation / second window of the app on the bottom screen
        return drawsBelow(dump(wms, "windows"), pkg); }
    static boolean drawsBelow(String all, String pkg) {
        String key = "package=" + pkg + " ", sep = "\n  Window #";
        for (int i = all.indexOf(key); i >= 0; i = all.indexOf(key, i + 1)) { // only the app's own window blocks (split() ran a regex over every window)
            int a = all.lastIndexOf(sep, i), b = all.indexOf(sep, i), z = all.indexOf("\n\n", Math.max(0, a)); if (a < 0) continue;
            if (z >= 0 && z < i) break; // past the window list: "Hiding System Alert Windows" repeats the app on top (Settings, permission pop-ups) and it counted as part of the last window, one on the bottom screen
            String blk = all.substring(Math.max(0, a), b < 0 ? all.length() : b);
            Matcher m = DISP_ID.matcher(blk);
            if (m.find() && !m.group(1).equals("0") && blk.contains("isVisible=true")) return true;
            if (b < 0) break; i = b;
        }
        return false;
    }
    static void bottom(String top, String bot, boolean screen, long ms) {
        // Thor Manager opened by itself for a game (bottom_dash) follows the black screen under it; opened with the AYN
        // button it owns the bottom screen until closed. Screen off closes either (it would keep drawing).
        if (autoDash && !screen) { autoDash = false; dashOn = false; ui.post(ThorGov::removeDash); }
        if (dashHidden != null && top != null && (isHome(top) ? !BLANK_PKG.equals(top) && dashHiddenApp : !top.equals(dashHidden) && !passing(top, visCls[0]))) dashHidden = null; // an app opened again shows its Apps page again
        if (dashOn && !autoDash) {
            if (!screen) { dashOn = false; ui.post(ThorGov::removeDash); blankFor = null; blankIsActivity = false; removeBlankTask(); }
            bottomState = "dash"; return;
        }
        if (Deck.holds(bot, screen, ms)) { bottomState = "app"; return; } // Apps: the user's app has the bottom screen
        if (screen && passing(top, visCls[0])) { blankSince = 0; return; } // a permission question, a share list: the bottom screen stays as it is
        boolean app = screen && appTop(top);
        if (autoDash && dashOn && blankFor == null) { if (++orphan >= 2) { orphan = 0; autoDash = false; dashOn = false; ui.post(ThorGov::removeDash); log("Thor Manager closed: the bottom screen went back to the launcher"); } } else orphan = 0; // nothing under it any more
        if (blankFor != null && app && autoDash && autoApps && !blankFor.equals(top) && on("bottom_apps") && !learnedBottom(top) && !keepBottom.contains(top)) { log("Apps page stays: " + blankFor + " -> " + top); blankFor = top; } // one app after another: nothing closes and opens again
        if (blankFor != null && !blankFor.equals(top)) { hideBlank("left " + blankFor); }
        if (screen && blankFor == null && !dashOn && ownBlank(bot, visCls[1])) { if (++strayBelow >= 3) { strayBelow = 0; blankIsActivity = false; removeBlankTask(); log("a black screen nobody needs was left on the bottom screen: removed"); } } else strayBelow = 0;
        // the black screen closed itself: double tap (or HOME sent to the bottom screen) -> bottom stays on for this app
        if (blankFor != null && blankIsActivity && System.currentTimeMillis() - blankShownAt > 2000 && !BLANK_PKG.equals(bot)) {
            recovered.add(blankFor); blankFor = null; blankIsActivity = false; log("bottom on (double tap)");
        }
        if (top != null && !recovered.isEmpty() && !recovered.contains(top)) recovered.clear();
        // learned on the fly (DS/3DS emulators, dual-screen games): every 5 s, does the app on top draw on the bottom screen?
        // yes -> bottom on now and remembered (pkg.bottom=1); a remembered app that draws nothing there for 60 s is forgotten
        if (screen && top != null && !isHome(top)) {
            // a new app gets the full delay before blanking and is checked at once (the learned flag is only a first guess)
            String bk = botKeyOf(top); boolean menu = !bk.equals(top); // an emulator's menu and its game are two things here: DS games use the bottom screen, melonDS's list doesn't
            if (!bk.equals(botKey)) { botUse = learnedBottom(top); botKey = bk; botTop = top; botSeenAt = botNewAt = ms; botDrew = false; blankSince = 0; botChkAt = 0; }
            if (ms - botChkAt >= (botUse && !botDrew ? 1000 : blankFor != null || botUse ? 2000 : 5000)) { // faster while black or in use: a DS game's bottom screen must come back quickly
                botChkAt = ms; String k = bk + ".bottom"; boolean known = "1".equals(learn.getProperty(k));
                if (usesOtherDisplay(top)) {
                    boolean twice = botDrew; botSeenAt = ms; botUse = botDrew = true;
                    if (!known && twice) { /* seen at two checks: an app that starts on the bottom screen and moves up at once (DroidDeck) was remembered as a dual-screen one */ learn.setProperty(k, "1"); save(learn, D + "/gov_learn.prop"); log("learn " + bk + " uses the bottom screen"); if (!menu) osd(appName(top) + " uses the bottom screen: kept on"); }
                    if (autoDash) { autoDash = false; dashOn = false; ui.post(ThorGov::removeDash); log("Thor Manager hidden: " + top + " draws on the bottom screen"); } // never over a game's bottom screen
                    if (blankFor != null && !under(top, bot)) hideBlank(top + " draws on the bottom screen");
                } else if (!botWait(botUse, botDrew, ms - botNewAt)) {
                    if (botUse) log(top + " draws nothing on the bottom screen now");
                    botUse = false; // nothing there now (emulator menu, settings): Thor Manager may show
                    if (known && ms - botSeenAt > 60000) { learn.remove(k); save(learn, D + "/gov_learn.prop"); log("learn " + bk + " no longer uses the bottom screen"); }
                }
            }
        }
        else if (screen && top != null) botTop = botKey = null; // home: the next start of the same emulator is a new one
        boolean want = (app ? on("bottom_apps") && !top.equals(dashHidden) : on("bottom_blank") && screen && top != null && !isHome(top) && gameLike(top)) && isHome(bot) && !ownAppBelow() && !recovered.contains(top) && !usesBottom(top) && !keepBottom.contains(top);
        boolean pause = screen && under(top, bot); // dual-screen game: black activity UNDER its bottom-screen window pauses Cocoon
        if (pause && blankFor == null && System.currentTimeMillis() - blankFailAt > 60000) { blankFor = top; showBlankAsync(true); log("bottom launcher paused under " + top + "'s bottom screen"); }
        if (!want && !pause) { blankSince = 0; if (blankFor != null && screen) hideBlank("needed"); }
        else if (blankFor == null && !kbUp && System.currentTimeMillis() - blankFailAt > 60000) { // typing on the bottom keyboard: nothing new over it
            if (blankSince == 0) blankSince = ms;
            else if (ms - blankSince >= (app ? 900L : known(top) ? 1000L : ci("bottom_delay", 6) * 1000L)) { // a new app: time to show it uses the bottom screen
                { blankFor = top; showBlankAsync(true); log("bottom blanked for " + top + (app ? " (an app)" : "")); if (!app) osd(on("bottom_dash") ? "Thor Manager on the bottom screen" : "Bottom screen off, double tap it to wake"); }
            }
        }
        if (autoDash && usesBottom(top)) { autoDash = false; dashOn = false; ui.post(ThorGov::removeDash); log("Thor Manager hidden: " + top + " uses the bottom screen"); } // a DS game started from its emulator's list
        if (screen && !kbUp && blankFor != null && blankFor.equals(top) && !dashOn && on(app ? "bottom_apps" : "bottom_dash") && !blankFor.equals(dashHidden) && !usesBottom(top)) {
            autoShow(app); log((app ? "Apps page" : "Thor Manager") + " on the bottom screen for " + top);
        } else if (autoDash && dashOn && blankFor != null && blankFor.equals(top) && autoApps != app && !paused && !wantPause) { // same app, but a game started in it or ended (emulators, DroidDeck)
            Dash d = dash; if (!app && !on("bottom_dash")) { autoDash = false; dashOn = false; ui.post(ThorGov::removeDash); }
            else if (d != null && pageFlip(app, Deck.page, System.currentTimeMillis() - d.touchAt)) { autoApps = app; int pg = app ? 1 : 0; log(app ? "back in the menus: Apps page" : "a game runs: Thor Manager's own page"); ui.post(() -> { Deck.page = pg; if (pg > 0) Deck.pageOpened(); d.kick(); }); }
            else if (!app) autoApps = false; // the Guide is open: it stays
        }
        bottomState = dashOn ? "dash" : pause && blankFor != null ? "used" : blankFor != null ? "blank" : recovered.contains(top) ? "recovered" : top != null && (usesBottom(top) || keepBottom.contains(top)) ? "used" : "on";
    }
    // bottom_pause: the game draws its bottom screen in a Presentation window (layer 31000, above activities at 21000), so
    // Cocoon's activity under it stays resumed and keeps rendering (~85% of a core). A black activity between them stops it.
    static boolean under(String top, String bot) { return on("bottom_pause") && top != null && !isHome(top) && !ownAppBelow() && (bot == null || isHome(bot) || BLANK_PKG.equals(bot)) && usesBottom(top) && !recovered.contains(top); }
    // ---- an app that isn't a game on the top screen (user 2026-12-26): Thor Manager opens on its Apps page, so a second app can go to the bottom screen.
    // Same black activity and same rules as under games; closed by hand it stays closed until the app is opened again.
    static volatile boolean autoApps, dashHiddenApp; static int orphan, strayBelow;
    static boolean appTop(String p) { return p != null && !isHome(p) && !p.equals(sPkg) && !passing(p, visCls[0]) && !gameLike(p); }
    static final Pattern PASSING = Pattern.compile("android|com\\.android\\.(systemui|intentresolver|credentialmanager)|com\\.(google\\.)?android\\.(permissioncontroller|packageinstaller)|com\\.google\\.android\\.gms");
    /** Android's own questions over an app (permissions, install, share, Magisk's root question): not an app someone opened. */
    static boolean passing(String p, String cls) { return p != null && (PASSING.matcher(p).matches() || cls != null && cls.endsWith("SuRequestActivity")); }
    static void autoShow(boolean app) { autoApps = app; Deck.nextPage = app ? 1 : 0; dashOn = autoDash = true; ui.post(ThorGov::showDash); }
    /** Change the page of a Thor Manager that opened by itself: at once when a game starts, but never away from the Guide, nor from under a finger. */
    static boolean pageFlip(boolean toApps, int page, long untouched) { return toApps ? page == 0 && untouched > 4000 || page == 1 : page != 2; }
    static String botKeyOf(String p) { return EMU.matcher(p).find() && onMenu(p) ? p + "~menu" : p; }
    static boolean learnedBottom(String p) { return "1".equals(learn.getProperty(botKeyOf(p) + ".bottom")); }
    static String botTop, botKey; static long botChkAt, botSeenAt, botNewAt; static boolean botDrew; // drew there since it came on top
    /** An app known for its bottom picture has just started: the picture comes some seconds later (melonDS 2-3 s, loading), Thor Manager must not fill the gap. */
    static boolean botWait(boolean use, boolean drew, long since) { return use && !drew && since < 20000; }
    static boolean known(String p) { // learned anything as a game (emulators: under pkg#game), or has a Thor Manager setting
        if (hands.contains(p) || learn.getProperty(p + ".api") != null || learn.getProperty(p + ".hz") != null || user.getProperty(p + ".hz") != null) return true;
        for (String k : learn.stringPropertyNames()) if (k.startsWith(p + "@") || k.startsWith(p + "#")) return true;
        return false;
    }
    // ---------------- button layout per game: Odin's Controller style, written the way its quick tile does
    // (mode 0 "Xbox style" = PS5/Xbox positions: bottom confirms; 1 "Standard" = as printed, Nintendo; 2 = buttons off)
    static final String[] NINTENDO = {"eden", "yuzu", "sudachi", "citron", "skyline", "strato", "melonds", "drastic", "azahar", "citra", "lime3ds",
        "dolphin", "cemu", "mupen64", "m64plus", "recompa", "bananative", "nxnative", "wiids", "mgba", "myboy", "pizzaboy", "snes9x", "nostalgia"};
    static boolean nintendo(String p) { if (p == null) return false; String l = p.toLowerCase(); for (String n : NINTENDO) if (l.contains(n)) return true; return false; }
    static int padSet = -1, padOff; // the mode this daemon last wrote, -1 = the user's own
    static int padMode() { return (int) num(getSys("temp_abxy_layout_mode"), 1); }
    static String getSys(String k) { // Settings provider over binder, like putSys (the settings command forks sh + cmd)
        try { String v = setting("GET_system", k, null); return v == null ? "" : v; }
        catch (Throwable e) { setCall = null; return sh("settings get system " + k).trim(); }
    }
    static void padWrite(int m) { putSys("temp_abxy_layout_mode", String.valueOf(m)); putSys("flip_button_layout", m == 0 ? "1" : "0"); putSys("no_create_gamepad_button_layout", m == 2 ? "1" : "0"); }
    static void pad(String top) { padApply(top); padShown = padSet >= 0 ? padSet : padMode(); } // shown in Thor Manager
    static void padApply(String top) {
        boolean game = top != null && !isHome(top) && (top.equals(sPkg) || (launcher(top) ? gameLike(top) : known(top) || nintendo(top)));
        String po = top == null ? null : user.getProperty(top + ".pad"); // Thor Manager > Controls: auto | xbox | nintendo
        int want = !game ? -1 : "xbox".equals(po) ? 0 : "nintendo".equals(po) ? 1 : !on("pad_layout") ? -1 : nintendo(top) ? 1 : 0;
        if (want == padSet) { padOff = 0; return; }
        if (want < 0 && padSet >= 0 && ++padOff < 4) return; // launch splashes and recents flash a non-game on top for a tick or two
        padOff = 0;
        String base = state.getProperty("pad");
        if (want < 0) { // back to the user's own style
            if (!sh("getprop sys.shutdown.requested").trim().isEmpty()) return; // a write while shutting down is lost: keep "pad" for the next start
            if (base != null) { padWrite((int) num(base, 1)); state.remove("pad"); save(state, D + "/gov.state"); }
            padSet = -1; return;
        }
        if (base == null) { int b = padMode(); if (b == 2) return; state.setProperty("pad", String.valueOf(b)); save(state, D + "/gov.state"); } // buttons off by choice: leave alone
        if (padMode() != want) { padWrite(want); log(appName(top) + ": " + (want == 1 ? "Nintendo button layout" : "PS5/Xbox button layout")); }
        padSet = want;
    }
    // the app on top: what the last live check saw (learned flag only until then); others: learned
    static boolean usesBottom(String pkg) { return pkg != null && pkg.equals(botTop) ? botUse : "1".equals(learn.getProperty(pkg + ".bottom")); }
    static volatile boolean botUse;
    static long lastDown, blankFailAt; static float downX, downY;
    static void showBlank() {
        if (blankView != null) return;
        try {
            Object[] bw = bottomWin(); if (bw == null) { blankFor = null; return; }
            Object dctx = bw[0]; blankWm = (WindowManager) bw[1]; int w = (Integer) bw[2], h = (Integer) bw[3];
            // 2024 (nav-bar panel) is touchable above apps; 2015 (secure overlay) is forced NOT_TOUCHABLE, so it is only the
            // fallback (still black, but taps would reach the home screen). NOT_FOCUSABLE: gamepad/keys stay with the game.
            for (int type : new int[]{2024, 2015}) {
                View v = new View((android.content.Context) dctx);
                v.setBackgroundColor(0xFF000000);
                v.setOnTouchListener((view, e) -> {
                    if (e.getActionMasked() == 0) { // ACTION_DOWN
                        long t = e.getEventTime();
                        if (t - lastDown < 400 && Math.abs(e.getX() - downX) < 200 && Math.abs(e.getY() - downY) < 200) {
                            String p = blankFor; if (p != null) recovered.add(p);
                            hideBlank("double tap");
                        }
                        lastDown = t; downX = e.getX(); downY = e.getY();
                    }
                    return true; // swallow: taps must not reach the home screen underneath
                });
                v.measure(w | 0x40000000, h | 0x40000000); v.layout(0, 0, w, h);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, type, 8 | 256 | 512, -1); // LAYOUT_IN_SCREEN|NO_LIMITS, OPAQUE
                lp.gravity = 48 | 3; lp.setTitle("ThorTunerBlank"); hwAccel(lp);
                try { blankWm.addView(v, lp); blankView = v; if (type != 2024) log("bottom overlay fell back to type " + type); return; }
                catch (Throwable t) { try { blankWm.removeView(v); } catch (Throwable t2) {} }
            }
            throw new RuntimeException("no window type accepted");
        } catch (Throwable t) { log("blank failed: " + t); blankFor = null; blankFailAt = System.currentTimeMillis(); }
    }
    static void hideBlank(String why) {
        String was = blankFor; blankFor = null;
        if (autoDash) { autoDash = false; dashOn = false; ui.post(ThorGov::removeDash); } // the game needs the bottom screen, or left
        if (blankIsActivity) { blankIsActivity = false; removeBlankTask(); }
        ui.post(() -> { if (blankView != null) { try { blankWm.removeView(blankView); } catch (Throwable t) {} blankView = null; } });
        if (was != null) log("bottom on (" + why + ")");
    }

    // ---------------- Standby: no input for standby_s (15 s) with the screen on -> both screens black with the running app's
    // icon + name (bottom) and time, date, battery (top). Nothing is paused or turned off. Any button, controller or touch
    // on either screen brings it back (the waking touch is swallowed; keys still reach the app).
    static volatile long lastInput = System.currentTimeMillis(), sbOffAt, sbReadyAt, lastMotion; static volatile boolean standby; static int sbScan; static boolean appSet;
    static volatile String lastLeft = ""; static volatile long lastLeftAt; // Thor Manager's battery estimate, shown on the standby face while fresh
    // Held in the hands (v5.0): the accelerometer's tiny hand tremor counts as activity, so a cutscene or a long read never trips standby;
    // a Thor lying on a table is still. Threshold follows the noise floor (fan vibration raises it). Only while the screen is on and standby is armed.
    static Object motL; static volatile Handler motH; static boolean motFail; static double motMean = -1, motNoise = 0.02;
    static void motionSync(boolean want) {
        if (ctx == null || motFail || want == (motL != null)) return;
        try {
            Object sm = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "sensor");
            if (want) {
                if (motH == null) { Thread lt = new Thread(() -> { Looper.prepare(); motH = new Handler(Looper.myLooper()); Looper.loop(); }, "motion"); lt.setDaemon(true); lt.start(); for (int i = 0; i < 20 && motH == null; i++) Thread.sleep(10); }
                Object sen = sm.getClass().getMethod("getDefaultSensor", int.class).invoke(sm, 1); if (sen == null) return; // accelerometer
                Class<?> li = Class.forName("android.hardware.SensorEventListener");
                Object l = java.lang.reflect.Proxy.newProxyInstance(li.getClassLoader(), new Class<?>[]{li}, (px, mth, args) -> {
                    if (mth.getName().equals("onSensorChanged")) { float[] v = (float[]) args[0].getClass().getField("values").get(args[0]); double m = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
                        if (motMean < 0) motMean = m; double d = Math.abs(m - motMean); motMean += (m - motMean) * 0.1;
                        if (d > Math.max(0.06, motNoise * 4)) lastMotion = System.currentTimeMillis(); else motNoise += (d - motNoise) * 0.01; return null; }
                    switch (mth.getName()) { case "hashCode": return System.identityHashCode(px); case "equals": return px == args[0]; case "toString": return "ThorMotion"; default: return null; } }); // the sensor service keeps listeners in a map
                sm.getClass().getMethod("registerListener", li, Class.forName("android.hardware.Sensor"), int.class, Class.forName("android.os.Handler")).invoke(sm, l, sen, 3, motH); motL = l;
            } else { sm.getClass().getMethod("unregisterListener", Class.forName("android.hardware.SensorEventListener")).invoke(sm, motL); motL = null; motMean = -1; }
        } catch (Throwable t) { log("motion: " + (t instanceof InvocationTargetException ? t.getCause() : t) + " (held-in-hand check off)"); motL = null; motFail = true; }
    }
    static boolean musicActive() { try { Object am = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "audio"); return (Boolean) am.getClass().getMethod("isMusicActive").invoke(am); } catch (Throwable t) { return false; } }
    static final List<Object[]> sbWins = new ArrayList<>(); // {wm, view}
    static final Set<String> sbWatched = Collections.synchronizedSet(new HashSet<>());
    // a reader per input device that has keys (buttons, controllers, both touchscreens); rescanned so controllers that
    // connect later are picked up. Touch: any event counts. Axes: only a move of 1/8 of the axis range (stick drift doesn't)
    static void watchInput() {
        File[] es = new File("/sys/class/input").listFiles(); if (es == null) return;
        for (File e : es) {
            String n = e.getName(); if (!n.startsWith("event") || sbWatched.contains(n) || sbSkip.contains(n)) continue; // known devices: no sysfs reads (was ~4% of the loop)
            String kc = read(e + "/device/capabilities/key");
            if (kc == null || kc.trim().replace("0", "").replace(" ", "").isEmpty()) { sbSkip.add(n); continue; }
            if (!sbWatched.add(n)) continue;
            boolean touch = (num(read(e + "/device/properties"), 0) & 2) != 0; // INPUT_PROP_DIRECT
            new Thread(() -> {
                int[][] ax = axes(n); byte[] ev = new byte[24];
                try (DataInputStream in = new DataInputStream(new FileInputStream("/dev/input/" + n))) {
                    while (true) {
                        in.readFully(ev);
                        int type = (ev[16] & 0xff) | (ev[17] & 0xff) << 8, code = (ev[18] & 0xff) | (ev[19] & 0xff) << 8, value = (ev[20] & 0xff) | (ev[21] & 0xff) << 8 | (ev[22] & 0xff) << 16 | ev[23] << 24;
                        if (type == 1 && code < 0x2ff) { String k = n + ":k" + code; if (value != 0) held.add(k); else held.remove(k); } // a held button (run, accelerate) is playing, not idle
                        if (type == 3 && !touch && code < 64 && ax[code] != null) { String k = n + ":a" + code; if ((long) Math.abs(value - ax[code][2]) * 4 > ax[code][1]) held.add(k); else held.remove(k); } // stick held over: no new events while it stays put
                        if (type == 1 || type == 2 || type == 3 && (touch || axis(ax, code, value))) { if (!touch && type != 2) padAt = System.currentTimeMillis(); input(); }
                    }
                } catch (Throwable t) { } finally { sbWatched.remove(n); held.removeIf(k -> k.startsWith(n + ":")); } // device gone: the rescan picks it up again
            }, "in-" + n).start();
        }
    }
    static final Pattern ABS = Pattern.compile("([0-9a-f]{4})\\s*: value (-?\\d+), min (-?\\d+), max (-?\\d+)");
    static int[][] axes(String ev) { // per axis code: {last counted value, range}, from getevent -p
        int[][] a = new int[64][]; Matcher m = ABS.matcher(sh("getevent -p /dev/input/" + ev));
        while (m.find()) { int c = Integer.parseInt(m.group(1), 16); if (c < 64) a[c] = new int[]{Integer.parseInt(m.group(2)), Integer.parseInt(m.group(4)) - Integer.parseInt(m.group(3)), Integer.parseInt(m.group(2))}; } // {last counted, range, resting value}
        return a;
    }
    static boolean axis(int[][] a, int code, int v) {
        int[] x = code < 64 ? a[code] : null; if (x == null || (long) Math.abs(v - x[0]) * 8 <= x[1]) return false;
        x[0] = v; return true;
    }
    static final Set<String> held = java.util.concurrent.ConcurrentHashMap.newKeySet(), sbSkip = new HashSet<>(); // sbSkip: input nodes without keys (sensors)
    static volatile long padAt; // the gamepad was last used
    static void input() { lastInput = System.currentTimeMillis(); if (standby) { standby = false; sbOffAt = lastInput; ui.post(ThorGov::standbyOff); } }
    static long sbTickAt, bootAt, sbTopAt; static String sbFor, sbTop;
    static void standbyTick(long ms, boolean screen) {
        if (ms - sbTickAt > 5000) lastInput = ms; sbTickAt = ms; // a gap = the SoC was suspended (lid closed before a screen-off tick ran): not idle time
        if (bootAt == 0) { String u = read("/proc/uptime"); double up = 0; try { up = Double.parseDouble(u.trim().split(" ")[0]); } catch (Exception e) { } bootAt = ms - (long) (up * 1000); }
        if (ms - bootAt < 180000) lastInput = ms; // no standby for 3 min after boot: it slowed the boot and Thor Tuner's own start
        if (!screen) { motionSync(false); lastInput = ms; if (standby) { standby = false; ui.post(ThorGov::standbyOff); } return; } // fresh 15 s after the screen comes on
        if (sbScan % 600 == 0) sbSkip.clear(); // a node number reused by a new controller
        if (sbScan++ % 10 == 0) watchInput();
        if (!held.isEmpty()) lastInput = ms; // a stick or button held down for 15 s: still playing
        motionSync(on("standby") && !standby); if (ms - lastMotion < 4000) lastInput = ms; // in your hands
        String a = vis[0] != null && !isHome(vis[0]) ? vis[0] : vis[1] != null && !isHome(vis[1]) ? vis[1] : null, name = a == null ? "Home" : gameTitle(a);
        if (standby && (!on("standby") || !java.util.Objects.equals(a, sbFor))) { // standby switched off, or another app opened under it (a launch): it goes
            standby = false; lastInput = sbOffAt = ms; log("standby off: " + (on("standby") ? "an app opened" : "switched off")); ui.post(ThorGov::standbyOff); return; }
        if (!java.util.Objects.equals(a, sbTop)) { sbTop = a; sbTopAt = ms; }
        boolean inGame = a != null && a.equals(sPkg);
        if (!standby && (boosting() || inGame && (ms - sStart < 60000 || diskTick(ms) >= 8))) lastInput = ms; // loading (user 2026-12-19: standby came up on every game's loading screen): launch boost, a game's first minute, storage reads (level/save loads)
        long idle = Math.max(5, ci("standby_s", 15)) * 1000L;
        if (inGame && fps >= 20 && !still(ms)) idle = Math.max(idle * 4, 60000); // the picture moves (cutscene, attract loop): a minute with no input, not 15 s (Banjo-Tooie cutscenes were frozen mid-scene)
        if (standby || !on("standby") || ms - lastInput < idle) return; // 0 or junk = standby after every touch
        if (grabsInput(a, ms)) { lastInput = ms; return; } // its pad input is invisible to us: no idle to judge
        if (ms - sbTopAt < 60000 && gameLike(a)) return; // a game's first minute on screen, before its session starts (or after a daemon restart): loading
        if (sPkg == null && a != null && musicActive()) { lastInput = ms; return; } // a video or music app playing (not a game): watching, not idle
        standby = true; sbFor = a; sbReadyAt = ms + 1300; log("standby: " + name); ui.post(() -> standbyOn(a, name)); // clocks/saver drop at sbReadyAt, once the face has faded in (it stuttered at lowest clocks)
    }
    // GameHub (RotMG) reads the pad itself and grabs it (EVIOCGRAB): our reader sees nothing, so standby fired every ~40 s mid-game
    // and the clock tests read the dips as "raise didn't help". Checked only when standby would fire, cached 60 s per app.
    static String grabPkg; static long grabAt; static boolean grabRes;
    static boolean grabsInput(String pkg, long ms) {
        if (pkg == null) return false;
        if (pkg.equals(grabPkg) && ms - grabAt < 60000) return grabRes;
        boolean r = false; File[] ps = new File("/proc").listFiles();
        if (ps != null) for (File p : ps) {
            if (r || !Character.isDigit(p.getName().charAt(0))) continue;
            String c = read(p + "/cmdline"); if (c == null || !(c.startsWith(pkg + ":") || c.startsWith(pkg + "\0") || c.trim().equals(pkg))) continue;
            File[] fs = new File(p, "fd").listFiles(); if (fs != null) for (File f : fs) try { if (f.getCanonicalPath().startsWith("/dev/input/")) { r = true; break; } } catch (Throwable t) { }
        }
        if (r && !(pkg.equals(grabPkg) && grabRes)) log("standby: " + pkg + " reads the controller itself, idle can't be seen: no standby in it");
        grabPkg = pkg; grabAt = ms; grabRes = r; return r;
    }
    static final Object appLock = new Object();
    static void appCtx() throws Exception { synchronized (appLock) { if (appSet) return; // inflating XML (adaptive) icons asks ActivityThread's Application for resources: app_process has none
        Class<?> at = Class.forName("android.app.ActivityThread"), ac = Class.forName("android.app.Application");
        Object th = at.getMethod("currentActivityThread").invoke(null), ap = ac.newInstance();
        Method m = Class.forName("android.content.ContextWrapper").getDeclaredMethod("attachBaseContext", Class.forName("android.content.Context")); m.setAccessible(true); m.invoke(ap, ctx);
        Field f = at.getDeclaredField("mInitialApplication"); f.setAccessible(true); f.set(th, ap); appSet = true; } }
    static void standbyOn(String app, String name) {
        if (!standby || !sbWins.isEmpty()) return;
        ui.postDelayed(() -> { if (standby) sbPower(true); }, 1300); ledsWant(false);
        Object icon = null;
        try {
            fonts();
            appCtx();
            if (app != null) { Object pm = ctx.getClass().getMethod("getPackageManager").invoke(ctx); // the system context's own resources can't load drawables here: read the icon from the app's resources
                Object ai = pm.getClass().getMethod("getApplicationInfo", String.class, int.class).invoke(pm, app, 0), res = pm.getClass().getMethod("getResourcesForApplication", String.class).invoke(pm, app);
                int id = ai.getClass().getField("icon").getInt(ai);
                if (id != 0) icon = res.getClass().getMethod("getDrawableForDensity", int.class, int.class, Class.forName("android.content.res.Resources$Theme")).invoke(res, id, 480, null); }
        } catch (Throwable t) { Throwable x = t; StringBuilder b = new StringBuilder(); while (x != null) { b.append(" <- ").append(x); x = x.getCause(); } log("standby icon:" + b); }
        int accent = accentOf(icon), bot = bottomDisplay();
        for (int id : bot > 0 ? new int[]{0, bot} : new int[]{0}) {
            try {
                Object[] dw = displayWin(id); WindowManager wm = (WindowManager) dw[1]; int w = (Integer) dw[2], h = (Integer) dw[3];
                Face v = new Face((android.content.Context) dw[0], id == 0, icon, name, accent); v.sub = app != null ? played(app) : "";
                v.setOnTouchListener((vv, e) -> { input(); return true; }); // swallow: the waking tap must not reach the app
                v.measure(w | 0x40000000, h | 0x40000000); v.layout(0, 0, w, h);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, 2024, 8 | 256 | 512, -3); // nav-bar panel: above apps and bars, touchable; NOT_FOCUSABLE: the app keeps focus; translucent for the fade-in
                lp.gravity = 48 | 3; lp.setTitle("ThorTunerStandby"); hwAccel(lp);
                v.setAlpha(0); wm.addView(v, lp); sbWins.add(new Object[]{wm, v}); ui.post(v); v.intro(); if (fltView != null) fltView.setVisibility(4); if (fltBot != null) { fltBot.setVisibility(4); fltBotVis = false; } /* a standby shorter than one check left it hidden */ // no scanlines over the standby face
            } catch (Throwable t) { log("standby window on display " + id + " failed: " + t); }
        }
        if (app != null && app.equals(sPkg) && !wantPause && !paused) ui.postDelayed(() -> { if (standby) new Thread(() -> sbFreeze(app, true), "sbFreeze").start(); }, 2000); // after the fade-in
    }
    // standby holds the game (SIGSTOP, no pause screen) and lets it go only once the face has faded out, so it doesn't render
    // through the exit animation and the clock ramp (user 2026-12-12: stutter on wake). The pause's own pids stay separate.
    static volatile String sbPids = ""; static final Object sbFzLock = new Object();
    // held with an input or focus event unanswered = "isn't responding" 5 s later (user 2026-12-12, melonDS): like pauseGuard, thaw it
    // just long enough to answer, then hold it again if standby is still up
    static void sbGuard(String pkg, String p) {
        while (p.equals(sbPids)) try { Thread.sleep(1000);
            synchronized (sbFzLock) { if (!p.equals(sbPids) || !inputPending(pkg)) continue; long t0 = System.currentTimeMillis(); signal(p, 18);
                while (inputPending(pkg) && System.currentTimeMillis() - t0 < 2000) Thread.sleep(40);
                if (standby && p.equals(sbPids) && !paused) signal(p, 19);
                else { sbPids = ""; if (!paused) { govQuietUntil = System.currentTimeMillis() + 3000; audRelease(); audCheck(pkg, p); } if (pausedPids.isEmpty()) { state.remove("paused"); save(state, D + "/gov.state"); } } // standby ended while thawed for input: the same wake path as sbFreeze's (this one skipped it = sound left stuck)
                log("standby: thawed " + appName(pkg) + " " + (System.currentTimeMillis() - t0) + " ms to answer Android"); }
        } catch (Throwable t) { log("standby guard: " + t); return; }
    }
    static void sbFreeze(String pkg, boolean on) { synchronized (sbFzLock) {
        if (on) { if (!standby || paused || wantPause || !sbPids.isEmpty() || !pkg.equals(sPkg)) return;
            String p = pidsOf(pkg); if (p.isEmpty() || !standby) return;
            if (pausedPids.isEmpty()) { state.setProperty("paused", p); save(state, D + "/gov.state"); } // a daemon restart thaws it
            audBefore = audTracks(sh("dumpsys media.audio_flinger"), p, false).keySet(); audHold(p); signal(p, 19); sbPids = p; log("standby: " + appName(pkg) + " held");
            new Thread(() -> sbGuard(pkg, p), "sbGuard").start(); }
        else { String p = sbPids; if (p.isEmpty()) return; if (!paused) { govQuietUntil = System.currentTimeMillis() + 3000; signal(p, 18); audRelease(); audCheck(sPkg, p); } sbPids = ""; // paused meanwhile: the pause owns it now
            if (pausedPids.isEmpty()) { state.remove("paused"); save(state, D + "/gov.state"); } log("standby: game let go"); } } }
    // standby: media muted, sensors off, Battery Saver on (not while charging); each undone on wake/screen off only if we did it
    // (gov.state sb = what was done), so a mute or saver the user set stays. Off the UI thread: shell calls take ~100 ms each.
    static volatile boolean sbPowWant; static final Object sbLock = new Object();
    static void sbTok(String t) { synchronized (stLock) { state.setProperty("sb", state.getProperty("sb", "") + t + " "); save(state, D + "/gov.state"); } }
    static void sbPower(boolean on0) {
        if (ctx == null) return; // self-test run
        sbPowWant = on0;
        new Thread(() -> { synchronized (sbLock) { boolean on = sbPowWant; try { // own lock: holding the class lock through these shell calls (~1.5 s) blocked every sysfs read (readSys) on the UI thread, so the standby exit animation drew 4 frames // the latest wish wins: threads can run out of order (an unmute that ran before the mute left games silent after unpausing)
            Object am = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "audio");
            // master mute, not stream mute: a muted stream reads volume 0 and Odin GameAssistant saves that 0 as the level (lid close/open)
            Method adj = am.getClass().getMethod("setMasterMute", boolean.class, int.class);
            if (on) {
                if (state.getProperty("sb") != null) return;
                state.setProperty("sb", ""); save(state, D + "/gov.state"); // recorded before each change (see sleepEnter)
                if (!(Boolean) am.getClass().getMethod("isMasterMute").invoke(am)) { sbTok("mute"); adj.invoke(am, true, 0); }
                if (Boolean.FALSE.equals(sensorsOff())) { sbTok("sensors"); sh("service call sensor_privacy 9 i32 1"); }
                if (saverWanted()) { sbTok("saver"); saverSet(true, null); }
                log("standby: off " + state.getProperty("sb", ""));
            } else {
                String did = state.getProperty("sb"); if (did == null) return;
                if (did.contains("mute")) adj.invoke(am, false, 0);
                if (did.contains("sensors")) { if (!slept) sh("service call sensor_privacy 9 i32 0"); else if (!state.getProperty("slept", "").contains("sensors")) sleptTok("sensors"); } // asleep: handed to the sleep record, sleepExit turns them back on (dropped before = sensors left off)
                if (did.contains("saver")) saverSet(false, "slept");
                state.remove("sb"); save(state, D + "/gov.state"); log("standby: back on " + did);
            }
        } catch (Throwable t) { log("standby power: " + (t instanceof InvocationTargetException ? t.getCause() : t)); } } }, "sbPower").start();
    }
    static void standbyOff() {
        sbPower(false); ledsWant(true); govQuietUntil = System.currentTimeMillis() + 3500; // waking: no lag judged until the game draws steadily again
        ui.postDelayed(() -> trimMem(false), 1500); // after the outro: trimming first freed the face's GPU buffers, so the exit animation never drew (user 2026-12-12)
        for (Object[] x : sbWins) { Face v = (Face) x[1]; v.gone = true; ui.removeCallbacks(v); v.outro(() -> { try { ((WindowManager) x[0]).removeView(v); } catch (Throwable t) { } }); } // reverse intro, 450 ms
        if (!sbWins.isEmpty()) log("standby off"); sbWins.clear();
        ui.postDelayed(() -> new Thread(() -> sbFreeze(null, false), "sbThaw").start(), PauseView.real(450) + 120); // the game draws again once the outro is done
        if (fltView != null) fltView.setVisibility(0);
    }
    // icon's dominant saturated colour (glow + battery fill); green when there is no icon or it is grey
    static int accentOf(Object icon) {
        int def = 0xFF34D399; if (icon == null) return def;
        try {
            android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(24, 24, android.graphics.Bitmap.Config.ARGB_8888);
            icon.getClass().getMethod("setBounds", int.class, int.class, int.class, int.class).invoke(icon, 0, 0, 24, 24);
            icon.getClass().getMethod("draw", android.graphics.Canvas.class).invoke(icon, new android.graphics.Canvas(bm));
            double r = 0, g = 0, bl = 0, w = 0;
            for (int y = 0; y < 24; y++) for (int x = 0; x < 24; x++) {
                int c = bm.getPixel(x, y), cr = c >> 16 & 255, cg = c >> 8 & 255, cb = c & 255;
                double sat = (Math.max(cr, Math.max(cg, cb)) - Math.min(cr, Math.min(cg, cb))) / 255.0, k = sat * sat * (c >>> 24) / 255.0;
                r += cr * k; g += cg * k; bl += cb * k; w += k;
            }
            bm.recycle();
            if (w < 3) return def;
            r /= w; g /= w; bl /= w; double m = 235 / Math.max(r, Math.max(g, Math.max(bl, 1))); // full brightness, same hue
            return 0xFF000000 | (int) Math.min(255, r * m) << 16 | (int) Math.min(255, g * m) << 8 | (int) Math.min(255, bl * m);
        } catch (Throwable t) { log("standby accent: " + (t instanceof InvocationTargetException ? t.getCause() : t)); return def; }
    }
    // Standby face. OLED burn-in: the whole block drifts 10 px/s (1 px per 100 ms frame) on a bouncing path over the full screen (never still, never the
    // same route: the angle shifts at every bounce) and dims to 45% over 10 min after the first 2.
    static class Face extends View implements Runnable {
        final boolean top; final Object icon; final String name; final int accent; final long born = System.currentTimeMillis(); String sub = "";
        // intro (v5.0): the screen eases to black (0.5 s), then each part arrives in turn (drawn live, not from the cache, while ip < 1):
        // clock scales in, date rises, battery bar fills to the charge; bottom: glow blooms, icon pops (slight overshoot), name/hint rise
        float ip = 1, fa = 1; // ip intro progress 0..1, fa = current element's fade (multiplies dim)
        void intro() { ip = 0; android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0, 1); float ds = android.animation.ValueAnimator.getDurationScale(); va.setDuration((long) (1800 / (ds > 0.05f ? ds : 1))); va.setInterpolator(new android.view.animation.LinearInterpolator()); introVa = va; // 1.8 s whatever the system animation speed (0.5x made it a blink)
            va.addUpdateListener(an -> { float t = (Float) an.getAnimatedValue(); float a = Math.min(1, t / 0.32f); setAlpha(a * a * (3 - 2 * a)); ip = t; invalidate(); });
            va.start(); }
        static float seg(float t, float a, float b) { float v = Math.max(0, Math.min(1, (t - a) / (b - a))); return 1 - (1 - v) * (1 - v) * (1 - v); } // ease-out cubic on [a,b]
        static float back(float t, float a, float b) { float v = Math.max(0, Math.min(1, (t - a) / (b - a))) - 1; return 1 + v * v * (2.4f * v + 1.4f); } // ease-out back (overshoot)
        // exit: the intro played backwards (parts leave in reverse order, the black fades out last), 0.45 s real time
        android.animation.ValueAnimator introVa;
        void outro(Runnable then) { if (introVa != null) introVa.cancel(); long d = PauseView.real(450); android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(Math.min(ip, 1), 0); va.setDuration(d);
            va.setInterpolator(new android.view.animation.LinearInterpolator());
            va.addUpdateListener(an -> { float t = (Float) an.getAnimatedValue(); float a = Math.min(1, t / 0.32f); setAlpha(a * a * (3 - 2 * a)); ip = t; invalidate(); });
            va.start(); ui.postDelayed(then, d + 30); }
        final android.graphics.Paint p = new android.graphics.Paint(), pf = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG); final android.graphics.Path clip = new android.graphics.Path(); boolean gone;
        float x = -1, y, ang = (float) (Math.random() * 2 * Math.PI), dim = 1;
        final float hw, up, down; // block extent around (x, y)
        final android.graphics.Typeface thin = font("InterVariable.ttf", 400), light = font("InterVariable.ttf", 500), reg = font("InterVariable.ttf", 600); // bolder (user: the 200 clock was too thin)
        Face(android.content.Context c, boolean top, Object icon, String name, int accent) {
            super(c); this.top = top; this.icon = icon; this.name = name; this.accent = accent; p.setAntiAlias(true); setBackgroundColor(0xFF000000);
            hw = top ? 380 : 360; up = top ? 175 : 250; down = top ? 230 : 190; BX = Math.max(hw, 340) + 8; BY = 130 + 340 + 8;
        }
        public void run() {
            if (gone) return;
            float W = getWidth(), H = getHeight(), m = 24, x0 = Math.min(hw + m, W / 2), x1 = Math.max(W - hw - m, W / 2), y0 = Math.min(up + m, H / 2), y1 = Math.max(H - down - m, H / 2);
            boolean first = x < 0; float ox = x, oy = y;
            if (first) { x = x0 + (float) Math.random() * (x1 - x0); y = y0 + (float) Math.random() * (y1 - y0); }
            x += 2 * (float) Math.cos(ang); y += 2 * (float) Math.sin(ang); // 10 px/s in 2 px steps at 5 fps (2026-12-19: was 1 px at 10 fps; standby on both screens cost ~12% of a core)
            float j = (float) (Math.random() - 0.5) * 0.6f; // bounce with a little jitter so the path never repeats
            if (x < x0 || x > x1) { ang = (float) Math.PI - ang + j; x = Math.max(x0, Math.min(x1, x)); }
            if (y < y0 || y > y1) { ang = -ang + j; y = Math.max(y0, Math.min(y1, y)); }
            long age = System.currentTimeMillis() - born; dim = age < 120000 ? 1 : Math.max(0.45f, 1 - (age - 120000) / 600000f * 0.55f);
            // hardware drawn from the cached block bitmap (filtered, sub-pixel), 5 redraws/s
            if (first) invalidate(); else invalidate((int) (Math.min(ox, x) - BX - 2), (int) (Math.min(oy, y) - BY - 2), (int) (Math.max(ox, x) + BX + 2), (int) (Math.max(oy, y) + down + 10));
            ui.postDelayed(this, 200);
        }
        int col(int c) { // dims on black (no alpha needed)
            float k = dim * fa; int r = (int) ((c >> 16 & 255) * k), g = (int) ((c >> 8 & 255) * k), b = (int) ((c & 255) * k); return (c & 0xFF000000) | r << 16 | g << 8 | b;
        }
        float text(android.graphics.Canvas c, String t, float cx, float by, float size, int col, android.graphics.Typeface tf, float ls) {
            p.setTypeface(tf); p.setTextSize(size); p.setLetterSpacing(ls); p.setColor(col(col)); float w = p.measureText(t); c.drawText(t, cx - w / 2, by, p); p.setLetterSpacing(0); return w;
        }
        // the block (clock/icon, glow, text) is drawn once into a bitmap and only copied as it drifts; rebuilt when the minute,
        // battery or dim level changes (software drawing of the whole block every frame cost ~20% CPU per screen)
        android.graphics.Bitmap cache, prev; String cacheKey; float BX, BY; long swapAt;
        final Runnable anim = new Runnable() { public void run() { if (gone) return; invalidate((int) (x - BX - 4), (int) (y - BY - 24), (int) (x + BX + 4), (int) (y + down + 30));
            if (System.currentTimeMillis() - swapAt < 680) ui.postDelayed(this, 16); } }; // 60 fps only for the 0.65 s change
        String keyC; long keyAt; // sysfs read at most once a second, not every frame
        String key() { long n = System.currentTimeMillis(); if (keyC == null || n - keyAt > 1000) { keyC = key0(); keyAt = n; } return keyC; }
        String key0() { String b = "/sys/class/power_supply/battery/"; if (top) clockSync(); return Math.round(dim * 20) + (top ? "|" + System.currentTimeMillis() / 60000 + "|" + TimeZone.getDefault().getID() + clk24 + Locale.getDefault() + "|" + read(b + "capacity") + read(b + "status") : ""); }
        @Override protected void onDraw(android.graphics.Canvas c) {
            c.drawColor(0xFF000000); if (x < 0) return;
            String k = key();
            if (cache == null || !k.equals(cacheKey)) {
                if (cache != null && ip >= 1 && cacheKey != null && !gone) { android.graphics.Bitmap t = prev; prev = cache; cache = t; swapAt = System.currentTimeMillis(); ui.post(anim); } // time/battery changed: old block slides up and out, new one in
                if (cache == null) cache = android.graphics.Bitmap.createBitmap((int) (2 * BX), (int) (BY + down + 8), android.graphics.Bitmap.Config.ARGB_8888); else cache.eraseColor(0);
                float sx = x, sy = y, si = ip; x = BX; y = BY; ip = 1; block(new android.graphics.Canvas(cache)); x = sx; y = sy; ip = si; cacheKey = k; // cached = the finished look
            }
            float sk = prev == null ? 1 : Math.min(1, (System.currentTimeMillis() - swapAt) / 650f), se = 1 - (1 - sk) * (1 - sk) * (1 - sk);
            if (ip >= 1 && se < 1) { p.setAlpha((int) (255 * (1 - se))); c.drawBitmap(prev, x - BX, y - BY - se * 16, p); p.setAlpha((int) (255 * se)); c.drawBitmap(cache, x - BX, y - BY + (1 - se) * 16, p); p.setAlpha(255); }
            else if (ip >= 1) c.drawBitmap(cache, x - BX, y - BY, pf);
            else { block(c); fa = 1; }
        }
        void block(android.graphics.Canvas c) {
            p.setStyle(android.graphics.Paint.Style.FILL);
            if (top) {
                Date d = now(); String t = clockText(d); boolean h12 = !clk24;
                p.setTypeface(thin); p.setTextSize(240); float tw = p.measureText(t);
                float ck = seg(ip, 0.22f, 0.75f), sc = 0.92f + 0.08f * ck; fa = ck; c.save(); c.scale(sc, sc, x, y - 40);
                text(c, t, x, y + 40, 240, 0xFFF2F2F2, thin, 0);
                if (h12) { p.setTypeface(reg); p.setTextSize(34); p.setLetterSpacing(0.1f); p.setColor(col(0xFF8A8A8A)); c.drawText(new java.text.SimpleDateFormat("a").format(d).toUpperCase(), x + tw / 2 + 14, y - 100, p); p.setLetterSpacing(0); }
                c.restore(); float dk = seg(ip, 0.42f, 0.88f); fa = dk;
                text(c, new java.text.SimpleDateFormat("EEEE  \u00b7  MMMM d").format(d).toUpperCase(), x, y + 120 + (1 - dk) * 18, 30, 0xFF8A8A8A, reg, 0.22f);
                String b = "/sys/class/power_supply/battery/", st = String.valueOf(read(b + "status")).trim(); int pct = (int) num(String.valueOf(read(b + "capacity")), 0);
                boolean chg = st.equals("Charging") || st.equals("Full");
                String left = System.currentTimeMillis() - lastLeftAt < 600000 ? lastLeft.replace(" \u00b7 ", "").toUpperCase() : "";
                String lbl = pct + "%" + (st.equals("Charging") ? "  ·  CHARGING" : st.equals("Full") ? "  ·  FULL" : "") + (left.isEmpty() || st.equals("Full") ? "" : "  ·  " + left);
                p.setTypeface(reg); p.setTextSize(28); p.setLetterSpacing(0.12f); float lw = p.measureText(lbl); p.setLetterSpacing(0);
                float bk = seg(ip, 0.55f, 0.95f); fa = bk;
                float bw = 58, bh = 28, gap = 16, l = x - (bw + 6 + gap + lw) / 2, by = y + 200 + (1 - bk) * 18, bt = by - 22;
                p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(2.5f); p.setColor(col(0xFF6A6A6A)); c.drawRoundRect(l, bt, l + bw, bt + bh, 9, 9, p);
                p.setStyle(android.graphics.Paint.Style.FILL); c.drawRoundRect(l + bw + 2, bt + 9, l + bw + 6, bt + bh - 9, 2, 2, p);
                p.setColor(col(chg ? 0xFF34D399 : pct <= 15 ? 0xFFFF5A4F : accent)); c.drawRoundRect(l + 5, bt + 5, l + 5 + (bw - 10) * Math.max(4, pct) / 100f * seg(ip, 0.62f, 1f), bt + bh - 5, 5, 5, p);
                p.setTypeface(reg); p.setTextSize(28); p.setLetterSpacing(0.12f); p.setColor(col(0xFF8A8A8A)); c.drawText(lbl, l + bw + 6 + gap, by, p); p.setLetterSpacing(0);
            } else {
                float sz = 240, icx = x, icy = y - 130;
                float gk = seg(ip, 0.15f, 0.85f), gr = 330 * (0.55f + 0.45f * gk);
                int a = (int) (0x60 * dim * gk) << 24, rgb = accent & 0xFFFFFF; // soft glow in the game's colour, blooming in
                p.setShader(new android.graphics.RadialGradient(icx, icy, gr, new int[]{a | rgb, (a >>> 1 & 0xFF000000) | rgb, rgb}, new float[]{0, 0.45f, 1}, android.graphics.Shader.TileMode.CLAMP));
                c.drawCircle(icx, icy, gr, p); p.setShader(null);
                float ik = back(ip, 0.25f, 0.7f); fa = seg(ip, 0.25f, 0.55f); c.save(); c.scale(0.8f + 0.2f * ik, 0.8f + 0.2f * ik, icx, icy);
                int l = (int) (icx - sz / 2), t = (int) (icy - sz / 2);
                if (icon != null) try {
                    c.save(); clip.reset(); clip.addRoundRect(l, t, l + sz, t + sz, 58, 58, android.graphics.Path.Direction.CW); c.clipPath(clip);
                    icon.getClass().getMethod("setBounds", int.class, int.class, int.class, int.class).invoke(icon, l, t, l + (int) sz, t + (int) sz);
                    icon.getClass().getMethod("setAlpha", int.class).invoke(icon, (int) (255 * dim * fa));
                    icon.getClass().getMethod("draw", android.graphics.Canvas.class).invoke(icon, c);
                    c.restore();
                } catch (Throwable e) { c.restore(); log("standby icon draw: " + (e instanceof InvocationTargetException ? e.getCause() : e)); }
                else { p.setColor(col(0xFF1C1C1E)); c.drawRoundRect(l, t, l + sz, t + sz, 58, 58, p); text(c, name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(), icx, icy + 40, 120, accent, light, 0); }
                c.restore(); float nk = seg(ip, 0.45f, 0.85f), rise = (1 - nk) * 20; fa = nk; y += rise;
                float ns = 54; p.setTypeface(reg); p.setTextSize(ns); while (ns > 30 && p.measureText(name) > 2 * hw) p.setTextSize(--ns); // long names shrink to fit
                text(c, name, x, y + 60, ns, 0xFFF2F2F2, reg, 0);
                fa = seg(ip, 0.55f, 0.92f); if (!sub.isEmpty()) text(c, sub, x, y + 112, 28, 0xFF8A8A8A, reg, 0);
                fa = seg(ip, 0.7f, 1f); text(c, "PRESS ANY BUTTON TO WAKE", x, y + (sub.isEmpty() ? 140 : 168), 24, 0xFF6A6A6A, reg, 0.22f); y -= rise; fa = 1;
            }
        }
    }

    // ---------------- AYN button (KEY_HOME 102 on "Odin Controller"): close the game that was on top
    // Reads the evdev node directly (no grab: Android still goes home as usual). Short press only, so long-press
    // functions keep working. Only apps the governor saw rendering as a game are closed.
    // The AYN button itself (gpio-keys 194) sends HOME to the bottom screen, so the game stays on the top screen: close it
    // straight away. Controller keys must also have taken you out of the game (MODE can be an in-game button).
    static void watchHome() { watchKeys("Odin Controller", 102, 316, true); watchKeys("gpio-keys", 194, 102, false); }
    static void watchKeys(String devName, int k1, int k2, boolean mustLeave) {
        new Thread(() -> {
            byte[] ev = new byte[24]; long downAt = 0, downEv = 0; String pkgAtDown = null; int taskAtDown = -1; boolean warned = false; int misses = 0;
            while (true) {
                String path = null;
                File[] es = new File("/sys/class/input").listFiles();
                if (es != null) for (File e : es) if (e.getName().startsWith("event") && devName.equals(read(e + "/device/name"))) path = "/dev/input/" + e.getName();
                if (path == null) { if (!warned && ++misses >= 12) { log("AYN button: " + devName + " input not found for 60 s"); warned = true; } /* Odin Controller registers a few s after boot/daemon start: not a fault */ try { Thread.sleep(5000); } catch (InterruptedException ie) { return; } continue; }
                try (DataInputStream in = new DataInputStream(new FileInputStream(path))) {
                    while (true) {
                        in.readFully(ev); // struct input_event (64-bit): timeval 16, type u16, code u16, value s32; little endian
                        int type = (ev[16] & 0xff) | (ev[17] & 0xff) << 8, code = (ev[18] & 0xff) | (ev[19] & 0xff) << 8, value = (ev[20] & 0xff) | (ev[21] & 0xff) << 8 | (ev[22] & 0xff) << 16 | ev[23] << 24;
                        if (type != 1 || (code != k1 && code != k2)) continue;
                        if (System.currentTimeMillis() - injectedAt < 1000) continue; // our own press (dashboard toggle)
                        long evMs = le(ev, 0) * 1000 + le(ev, 8) / 1000; // press length from the kernel's timestamps: a slow reader can't turn a tap into a long press
                        if (value == 1 && (standby || System.currentTimeMillis() - sbOffAt < 1000)) { downEv = 0; continue; } // it only woke the screens from standby
                        if (value == 1) { downAt = System.currentTimeMillis(); downEv = evMs; pkgAtDown = vis[0]; taskAtDown = topTaskId; log("AYN key " + code + " on " + pkgAtDown); }
                        else if (value == 0 && evMs - downEv < 800 && downEv > 0) { downEv = 0; String p = pkgAtDown; int tk = taskAtDown; String dev = path; new Thread(() -> { if (mustLeave) closeIfLeft(p, tk); else if (on("ayn_dash")) toggleDash(dev); else if (on("home_kill") && isGame(p)) { closeGame(p, tk); dismissDash(dev); } }).start(); }
                    }
                } catch (Throwable t) { try { Thread.sleep(2000); } catch (InterruptedException ie) { return; } }
            }
        }, "ayn-" + devName).start();
    }
    static long le(byte[] b, int o) { long v = 0; for (int i = 7; i >= 0; i--) v = v << 8 | (b[o + i] & 0xff); return v; }
    static void closeIfLeft(String pkg, int task) {
        if (!on("home_kill") || !isGame(pkg)) return;
        for (int i = 0; i < 10; i++) {
            try { Thread.sleep(150); } catch (InterruptedException e) { return; }
            if (!pkg.equals(visibleTop()[0])) { closeGame(pkg, task); return; }
        }
        log("AYN button: " + pkg + " stayed on top, not closed");
    }
    static boolean isGame(String pkg) { return pkg != null && !isHome(pkg) && !pkg.equals("dev.claude.thortuner") && (pkg.equals(sPkg) || known(pkg) && gameLike(pkg)); }
    // Is this app a game at all? Only games get sessions, learning, Thor Manager and the black bottom screen; other apps
    // (Discord, YouTube, the store) only get the launch boost. Checked once per app: Android's game category (what the Play
    // Store and Game Mode use), an emulator / game launcher, a Thor Manager setting, or a game engine inside the APK.
    static final Map<String, Boolean> games = new java.util.concurrent.ConcurrentHashMap<>(); // asked by the governor and by the AYN button's thread
    static final Pattern ENGINE = Pattern.compile("lib/[^/]+/lib(unity|il2cpp|UE4|Unreal|UnrealGame|godot_android|cocos2d\\w*|cocos\\w*|yoyo|gdx|SDL2|fmod|AkSoundEngine|xash|love|renpython|retroarch)\\.so");
    static boolean gameLike(String p) {
        if (p == null || isHome(p) || p.equals("dev.claude.thortuner")) return false;
        if (launcher(p)) return launcherGame(p) != null; // DroidDeck / GameNative / GameHub / Peanuts Native: a game only while one of its games runs (their menus launch games, they aren't one)
        if (EMU.matcher(p).find() && onMenu(p)) return false; // an emulator's game list / settings: an app
        if (EMU.matcher(p).find() || hands.contains(p) || user.getProperty(p + ".hz") != null || user.getProperty(p + ".perf") != null) return true;
        return games.computeIfAbsent(p, k -> {
            try {
                Object pm = ctx.getClass().getMethod("getPackageManager").invoke(ctx);
                Object ai = pm.getClass().getMethod("getApplicationInfo", String.class, int.class).invoke(pm, k, 0);
                Class<?> c = ai.getClass();
                if (c.getField("category").getInt(ai) == 0 || (c.getField("flags").getInt(ai) & (1 << 25)) != 0) return true; // CATEGORY_GAME / FLAG_IS_GAME
                List<String> apks = new ArrayList<>(); apks.add((String) c.getField("sourceDir").get(ai));
                String[] sp = (String[]) c.getField("splitSourceDirs").get(ai); if (sp != null) apks.addAll(Arrays.asList(sp));
                for (String a : apks) try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(a)) {
                    for (Enumeration<? extends java.util.zip.ZipEntry> e = z.entries(); e.hasMoreElements(); ) if (ENGINE.matcher(e.nextElement().getName()).matches()) return true;
                } catch (IOException e) { }
                String nl = (String) c.getField("nativeLibraryDir").get(ai); String[] fs = nl == null ? null : new File(nl).list();
                if (fs != null) for (String f : fs) if (ENGINE.matcher("lib/x/" + f).matches()) return true;
                log(appName(k) + " is not a game: no session, launch boost only");
                return false;
            } catch (Throwable t) { return true; } // not a package (self-test, special layers): don't block
        });
    }
    // The AYN button also toggles Odin's dashboard (com.odin.dualscreen.assistant) on the bottom screen. After closing the
    // game, if it opened, press the button once more (written into the gpio-keys node) to toggle it off.
    static volatile long injectedAt;
    // A press while its open animation runs is ignored: wait it out, press, check, once more if still open.
    // Thor Manager on the AYN button (ayn_dash): Odin's dashboard (com.odin.dualscreen.assistant TccServices, fed by the
    // framework's action.tcc.button.key.event; the intent firewall doesn't filter it) is switched off so the press opens Thor
    // Manager straight away instead of flashing Odin's dashboard first. ayn_dash off / uninstall.sh: enabled again.
    static final String TCC = "com.odin.dualscreen.assistant/.services.TccServices"; static long odinAt; static boolean odinChecked;
    static void odinDashSync() {
        boolean off = on("ayn_dash"), isOff = "off".equals(state.getProperty("odin_tcc")), first = !odinChecked; odinChecked = true;
        if (off == isOff && !(off && first)) return;
        // a disabled service keeps running in the persistent app (force-stop doesn't kill it): stop it, then kill the process
        // (Android restarts the app at once, without the service). Once per ThorGov start too, in case it survived.
        if (off) { if (isOff && !sh("dumpsys activity services com.odin.dualscreen.assistant").contains("TccServices")) return;
            sh("pm disable " + TCC + "; am stopservice -n " + TCC + "; sleep 0.5; kill $(pidof com.odin.dualscreen.assistant)"); state.setProperty("odin_tcc", "off"); log("AYN button: Odin's dashboard off (Thor Manager opens directly)"); }
        else { sh("pm enable " + TCC + "; am startservice -n " + TCC); state.remove("odin_tcc"); log("AYN button: Odin's dashboard back"); }
        save(state, D + "/gov.state");
    }
    static boolean odinUp() { return dump(wms, "windows").contains(" com.odin.dualscreen.assistant}"); }
    static void dismissDash(String path) {
        if ("off".equals(state.getProperty("odin_tcc"))) return; // Odin's dashboard is off: nothing to close
        try {
            for (int i = 0; i < 8 && !odinUp(); i++) Thread.sleep(200);
            if (!odinUp()) return; // it never opened: nothing to log
            for (int k = 0; k < 2 && odinUp(); k++) {
                Thread.sleep(450);
                if (!odinUp()) return;
                try (FileOutputStream o = new FileOutputStream(path)) {
                    injectedAt = System.currentTimeMillis();
                    o.write(ev(1, 194, 1)); o.write(ev(0, 0, 0)); Thread.sleep(120); o.write(ev(1, 194, 0)); o.write(ev(0, 0, 0));
                }
                Thread.sleep(700);
            }
            log(odinUp() ? "AYN button: Odin dashboard stayed open" : "AYN button: closed the Odin dashboard");
        } catch (Throwable t) { log("AYN button: dashboard close failed " + t); }
    }
    static byte[] ev(int type, int code, int value) { // struct input_event; the kernel stamps the time
        byte[] b = new byte[24];
        b[16] = (byte) type; b[17] = (byte) (type >> 8); b[18] = (byte) code; b[19] = (byte) (code >> 8);
        b[20] = (byte) value; b[21] = (byte) (value >> 8); b[22] = (byte) (value >> 16); b[23] = (byte) (value >> 24);
        return b;
    }
    // a game left in the background that keeps an audio stream playing (Eden, emulators: silence, but the audio HAL +
    // audioserver stayed ~50% of a core for 2 h on 2026-12-11) is closed after 2 min, if "Close the game" (home_kill) is on
    static final Map<String, Long> bgAudio = new HashMap<>(); static long bgAudioAt; static boolean bgAudioErr;
    static void bgAudioGuard(long ms) {
        if (ms - bgAudioAt < 10000) return; bgAudioAt = ms;
        if (!on("home_kill")) { bgAudio.clear(); return; }
        Set<String> now = new HashSet<>();
        try {
            Object am = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "audio"), pm = ctx.getClass().getMethod("getPackageManager").invoke(ctx);
            for (Object c : (List<?>) am.getClass().getMethod("getActivePlaybackConfigurations").invoke(am)) {
                Class<?> k = c.getClass(); if ((Integer) k.getMethod("getPlayerState").invoke(c) != 2) continue; // 2 = started
                String[] ps = (String[]) pm.getClass().getMethod("getPackagesForUid", int.class).invoke(pm, (Integer) k.getMethod("getClientUid").invoke(c));
                if (ps != null) for (String p : ps) if (isGame(p) && !p.equals(Deck.gamePkg) && !p.equals(vis[0]) && !p.equals(vis[1]) && !p.equals(sPkg)) now.add(p);
            }
        } catch (Throwable t) { if (!bgAudioErr) { bgAudioErr = true; log("background audio check: " + (t instanceof InvocationTargetException ? t.getCause() : t)); } return; }
        bgAudio.keySet().retainAll(now);
        for (String p : now) { long since = bgAudio.computeIfAbsent(p, x -> ms);
            if (ms - since >= 120000) { bgAudio.remove(p); log("background: " + p + " kept playing audio for 2 min after you left it"); closeGame(p, -1); } }
    }
    static void closeGame(String pkg, int task) { closeGame(pkg, task, false); }
    static void closeGame(String pkg, int task, boolean asked) { // asked = Thor Manager's button: any non-home app
        if (!asked && (!on("home_kill") || !isGame(pkg))) return;
        try {
            if (task >= 0) atm.getClass().getMethod("removeTask", int.class).invoke(atm, task); // gone from recents
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            am.getClass().getMethod("forceStopPackage", String.class, int.class).invoke(am, pkg, 0);   // and fully stopped
            log("AYN button: closed " + pkg); osd("Closed " + nameOf(pkg));
        } catch (Throwable t) { log("AYN button: close failed " + t); }
    }


    // ---------------- Thor Manager: the AYN button's dashboard on the bottom screen
    // Drawn by this daemon from its own fields (no IPC, no WebView) into one hardware-accelerated window on the bottom
    // display: type 2024 (touchable above apps), NOT_FOCUSABLE so the gamepad stays with the game. Data refreshes every
    // 265 ms (half the header cursor's 530 ms blink); it animates at 60 fps only while something moves (open/close,
    // a new activity line sliding in, a pressed button). The black BlankActivity underneath stops Cocoon rendering.
    static volatile boolean dashOn; static volatile Dash dash; static volatile long[] frames;
    // what the governor just did (was a text overlay top left of the game): Thor Manager's NOW line and ACTIVITY feed
    // kind: u = sped up, d = slowed down, p = cores off, w = cores back on, b = apps held back, h = heat, i = info
    static final String[] actMsg = new String[6], actTime = new String[6]; static final char[] actKind = new char[6]; static volatile int actN; static volatile long actAt;
    static void osd(String msg) { osd('i', msg); }
    static volatile String toast; static volatile long toastAt;
    static void note(String msg) { osd(msg); toast = msg; toastAt = System.currentTimeMillis(); Dash d = dash; if (d != null) d.kick(); }
    static final Object actLock = new Object(); // several threads report here: two at once wrote the same line
    static void osd(char kind, String msg) {
        String at = String.format("%tR", now());
        synchronized (actLock) { int i = actN % actMsg.length; actTime[i] = at; actMsg[i] = msg; actKind[i] = kind; actN++; actAt = System.currentTimeMillis(); }
        // no redraw here: Thor Manager picks it up on its next 1 s frame (events come in bursts)
    }
    static boolean fontsOk;
    static final Object fontLock = new Object(), pauseGameLock = new Object(); // own locks: pauseGame held the class lock while waiting for the pause screen, whose fonts() needed it = 6 s stall, game never frozen
    static void fonts() throws Exception { synchronized (fontLock) { if (!fontsOk) { Class.forName("android.graphics.Typeface").getMethod("loadPreinstalledSystemFontMap").invoke(null); fontsOk = true; } } }
    static volatile boolean autoDash; static volatile String dashHidden; // dashHidden: hidden by hand, stays black for that game
    static void toggleDash(String dev) {
        if (autoDash) { autoDash = false; dashHidden = blankFor; dashHiddenApp = autoApps; }
        Dash cur = dash; boolean shown = dashOn && cur != null && !cur.gone; // a stale flag with no view on screen must open, not "close" nothing
        boolean open = dashOn = !shown;
        ui.post(open ? ThorGov::showDash : ThorGov::removeDash);
        if (dev != null) dismissDash(dev); // Odin's own dashboard toggles on the same press (none for the file trigger)
        try { Thread.sleep(300); } catch (InterruptedException e) { return; } // the press's HOME lands on the bottom screen first
        if (Deck.active()) { Deck.raise(); return; } // an app under Thor Manager stays there
        if (!open) afterDash();
        else if (dashOn) { blankFor = null; blankIsActivity = false; String t = visibleTop()[0]; showBlankAsync(t != null && !isHome(t)); }
    }
    // closed: black again if the app on top still wants that, else Cocoon (and gamepad focus back to the game)
    static void afterDash() {
        if (Deck.active()) { log("Thor Manager closed: the app is under it"); return; }
        String top = visibleTop()[0]; boolean game = top != null && !isHome(top);
        if (game && !appTop(top) && on("bottom_blank") && lastScreen && !recovered.contains(top) && !keepBottom.contains(top) && !usesBottom(top)) {
            blankFor = top; blankIsActivity = false; showBlankAsync(true); log("Thor Manager closed: bottom off for " + top);
        } else { blankFor = null; blankIsActivity = false; removeBlankTask(); if (game) refocusGame(); log("Thor Manager closed"); }
    }
    static void showDash() {
        if (!dashOn) return;
        Deck.page = Deck.nextPage; Deck.nextPage = 0; if (Deck.page > 0) Deck.pageOpened();  if (Deck.apps.isEmpty()) Deck.loadApps(); // ready before the Apps button is tapped
        if (dash != null) dash.gone(); // reopened while the close animation ran
        try {
            fonts();
            Object[] bw = bottomWin(); if (bw == null) throw new IllegalStateException("no bottom display");
            WindowManager wm = (WindowManager) bw[1]; int w = (Integer) bw[2], h = (Integer) bw[3];
            Dash v = new Dash((android.content.Context) bw[0], wm);
            // NOT_FOCUSABLE|IN_SCREEN|NO_LIMITS|HARDWARE_ACCELERATED, TRANSLUCENT (v5.8: Top screen views show through holes in it; Thor Manager itself still paints every pixel black first)
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, 2024, 8 | 256 | 512 | 0x01000000, -3);
            lp.gravity = 48 | 3; lp.setTitle("ThorManager"); hwAccel(lp);
            v.setAlpha(0f); wm.addView(v, lp); dash = v; v.kick(); log("Thor Manager shown");
        } catch (Throwable t) { dashOn = false; log("Thor Manager failed: " + t); }
    }
    // RAM: app_process gets no onTrimMemory from the system, so hwui's caches for our windows (Thor Manager, standby, HDR)
    // stayed in the native heap for good. Trimmed by hand when a window goes, on screen off, and every 5 min outside games.
    static long trimAt;
    static long pssKb() { String r = grepLine("/proc/self/smaps_rollup", "Pss:"); return r == null ? -1 : num(r.replaceAll("[^0-9 ]", " ").trim(), -1); }
    static void trimMem(boolean logIt) {
        trimAt = System.currentTimeMillis(); if (ui == null) return;
        ui.postDelayed(() -> {
            long b = logIt ? pssKb() : 0;
            try { Class<?> c = Class.forName("android.view.WindowManagerGlobal"); Object g = c.getMethod("getInstance").invoke(null); c.getMethod("trimMemory", int.class).invoke(g, 80); } catch (Throwable t) { }
            try { Class.forName("android.graphics.HardwareRenderer").getMethod("trimMemory", int.class).invoke(null, 80); } catch (Throwable t) { }
            System.gc(); Runtime.getRuntime().gc();
            if (logIt) log("memory trimmed: " + b / 1024 + " -> " + pssKb() / 1024 + " MB");
        }, 1500);
    }
    static void removeDash() { dashOn = false; Dash d = dash; if (d != null) d.kick(); } // fades out, then removes itself
    static void dashButton(boolean close) {
        if (autoDash) { autoDash = false; if (!close) { dashHidden = blankFor; dashHiddenApp = autoApps; } }
        dashOn = false; ui.post(ThorGov::removeDash);
        new Thread(() -> {
            if (close) { String top = visibleTop()[0]; int task = topTaskId; if (top != null && !isHome(top)) { closeGame(top, task, true); try { Thread.sleep(500); } catch (InterruptedException e) { } } }
            afterDash();
        }, "dash").start();
    }
    static android.graphics.Typeface font(String f, int wght) {
        boolean mono = f.startsWith("JetBrains");
        try {
            android.graphics.Typeface.Builder tb = new android.graphics.Typeface.Builder(new File(M + "/fonts/" + f));
            if (wght > 0) tb.setFontVariationSettings("'wght' " + wght);
            android.graphics.Typeface t = tb.build(); if (t != null) return t;
        } catch (Throwable e) { }
        android.graphics.Typeface base = mono ? android.graphics.Typeface.MONOSPACE : android.graphics.Typeface.DEFAULT;
        return android.graphics.Typeface.create(base, wght > 0 ? wght : f.contains("Bold") ? 700 : 400, false);
    }
    static String learning() {
        if (boosting() && !standby) return "Loading: " + (lbCut > 0 ? "clocks eased for heat" : "full clocks") + " until it has loaded";
        if (sPkg == null) return "Idle: no game rendering";
        if (hot()) return "Hot: clocks limited, learning paused";
        String r = curHz + " Hz" + ("set".equals(hzMode) ? "" : "auto".equals(hzMode) ? " (auto)" : "app".equals(hzMode) ? " (set by the game)" : "forced".equals(hzMode) ? " (Thor Tuner list)" : " (default; 60/120 in Game settings)");
        if (searching) return r + ": finding the lowest clocks for " + target + " fps";
        return r + ": holding the lowest clocks that keep " + target + " fps";
    }
    // Thor Manager untouched for 15 s: the bottom panel's own backlight goes to ~1.5% (OLED burn-in, power, heat); the
    // value it had is kept in gov.state (bl1) so a tap, closing the dash or a daemon restart puts it back
    static final String BL = "/sys/class/backlight/panel1-backlight/brightness"; static final long BL_LOW = 60; // of 4095, ~9 nits
    // only Thor Manager dims the bottom panel; at its dim level with no Thor Manager on screen for ~3 s (a restart or
    // close racing the restore left it there once) it goes back to the saved brightness, else full
    static int blStuck;
    static void dimGuard() {
        long b1 = num(read(BL), -1);
        // lid opened, top lit but the bottom backlight still 0 for ~3 s (user 2026-12-11: bottom stayed off after opening the lid): light it
        if (b1 == 0 && num(read(BL0), 0) > 0) { if (++blStuck >= 3) { blStuck = 0; write(BL, bl1Saved()); log("bottom backlight was still off with the screen on: turned back on"); } return; }
        if (dash != null || b1 != BL_LOW) { blStuck = 0; return; }
        if (++blStuck < 3) return;
        blStuck = 0; write(BL, bl1Saved());
        state.remove("bl1"); save(state, D + "/gov.state"); log("bottom screen was left dim with Thor Manager closed: brightness restored");
    }
    static void backlight(boolean low) {
        long cur = num(read(BL), -1); if (cur < 0) return;
        // only a real brightness is saved: a panel read as 0 (off) once saved bl1=0 and every restore turned the bottom black
        if (low) { if (cur > BL_LOW) { state.setProperty("bl1", String.valueOf(cur)); save(state, D + "/gov.state"); write(BL, BL_LOW); } } // already darker than the dim level: leave it (it got brighter)
        else { if (cur == BL_LOW) write(BL, bl1Saved()); if (state.remove("bl1") != null) save(state, D + "/gov.state"); }
    }
    static long bl1Saved() { long r = botRaw(heatDim * autoDim()); if (r > 0) return r; r = botAndroid(); if (r > 0) return Math.max(BL_LOW + 1, Math.round(r * heatDim * autoDim())); long b = num(state.getProperty("bl1"), 4095); return b > BL_LOW ? b : 4095; } // bottom slider set: Thor Manager lights up to it
    // Thor Manager. Same design system as the Thor Tuner app (6.0, :root in index.html): OLED black, surfaces told apart by tone and one
    // light from above (no outlines), Inter with tabular figures, sentence case, one accent (System theme), green/amber/red only for state
    static class Dash extends View implements Runnable {
        static final int WHITE = 0xFFF4F4F5, DIM = 0xFFA1A1A8, MUTE = 0xFF74747C, S1 = 0xFF101011, S1B = 0xFF0B0B0C, S2 = 0xFF19191B, S3 = 0xFF242427, WELL = 0xFF0A0A0B, OK = 0xFF34D399, HOT = 0xFFFF5A4F, ORANGE = 0xFFFF9F0A;
        static android.graphics.Typeface R4, R6, R7, MONO, MONOB;
        // v5.0 look shared with the Thor Tuner app's bottom screen: accent = the System theme (OLED white), sliding spring pills, gradient
        // cards with an accent mark, ring gauges, icon buttons
        static int ACC = 0xFFFFFFFF, INK = 0xFF000000;
        static void accent() { String t = String.valueOf(read(D + "/theme")).trim();
            int[] a = t.equals("blue") ? new int[]{0xFF3D8BFF, -1} : t.equals("cyan") ? new int[]{0xFF22C7E6, 0} : t.equals("green") ? new int[]{0xFF2BD47F, 0} : t.equals("purple") ? new int[]{0xFF9B5CFF, -1}
                : t.equals("pink") ? new int[]{0xFFFF4FAE, -1} : t.equals("red") ? new int[]{0xFFFF4D4D, -1} : t.equals("orange") ? new int[]{0xFFFF8A33, 0} : t.equals("gold") ? new int[]{0xFFF5C542, 0}
                : t.equals("material") ? new int[]{0xFFD0BCFF, 0} : new int[]{0xFFFFFFFF, 0};
            ACC = a[0]; INK = a[1] == -1 ? 0xFFFFFFFF : 0xFF000000; }
        final java.util.HashMap<Long, android.graphics.Shader> cardSh = new java.util.HashMap<>(); // card gradients made once (were allocated every frame)
        final java.util.HashMap<Integer, float[]> spr = new java.util.HashMap<>(); final long sprBase = System.currentTimeMillis();
        float spring(int key, float target) { // damped spring (ratio ~0.67: a small overshoot), stepped per frame; frames run fast until it settles
            long now = System.currentTimeMillis(); float tn = now - sprBase; float[] v = spr.get(key); if (v == null || dim) { spr.put(key, new float[]{target, 0, tn}); return target; } // dimmed: no motion, values just jump // ms since the view opened: a float can't hold epoch ms (steps of ~2 min)
            float dt = Math.max(0, Math.min(0.05f, (tn - v[2]) / 1000f)); v[2] = tn;
            for (int i = 0; i < 4; i++) { float h = dt / 4, a = 320 * (target - v[0]) - 24 * v[1]; v[1] += a * h; v[0] += v[1] * h; }
            if (Math.abs(target - v[0]) > 0.5f * s || Math.abs(v[1]) > 5 * s) animUntil = Math.max(animUntil, now + 40); else { v[0] = target; v[1] = 0; }
            return v[0]; }
        final android.graphics.RectF arcR = new android.graphics.RectF();
        void ring(android.graphics.Canvas c, int key, float cx, float cy, float r, float f, int col) { // 270 degree gauge, sweeps to f with the spring
            float v = Math.max(0, Math.min(1, spring(key, Math.max(0, Math.min(1, f)) * 1000) / 1000f)); arcR.set(cx - r, cy - r, cx + r, cy + r);
            st.setStrokeWidth(9 * s); st.setStrokeCap(android.graphics.Paint.Cap.ROUND); st.setColor(S3); c.drawArc(arcR, 135, 270, false, st);
            if (v > 0.003f) { st.setStrokeWidth(17 * s); st.setColor(0x26000000 | col & 0xFFFFFF); c.drawArc(arcR, 135, 270 * v, false, st); st.setStrokeWidth(9 * s); /* its glow */ st.setColor(col | 0xFF000000); /* grad() colours carry no alpha byte */ c.drawArc(arcR, 135, 270 * v, false, st); }
            st.setStrokeCap(android.graphics.Paint.Cap.BUTT); }
        final WindowManager wm; final android.graphics.Paint p = new android.graphics.Paint(), st = new android.graphics.Paint();
        float open, s = 1; long dataAt, touchAt = System.currentTimeMillis(); boolean gone, dim, waking; int pressed = -1, n, tab; // tab 1 = game settings
        final float[][] hits = new float[160][]; int hn; // touch targets laid out by the last onDraw: l, t, r, b, id
        float ty; // current draw offset (translate) so touch targets match what is drawn
        int drag = -1, briShown = -1, botShown = -1, ledShown2 = -1, volShown = -1, satShown = -1, volMaxV = 15; float slW; long dragAt; // sliders: 130 brightness, 131 volume, 132 saturation
        final float[] btn5 = new float[4], flyR = new float[4]; volatile android.graphics.Bitmap flyBm; volatile long flyAt; volatile boolean flyFlash = true;
        final float[][] galR = new float[8][4]; volatile android.graphics.Bitmap backBm; volatile long backAt; final float[] backR = new float[4];
        // the gallery picture coming home: in from the top edge, down into its tile (small settle), then it fades into the tile
        void flyBack(android.graphics.Bitmap th, String f, long delay) { int i = galFiles.indexOf(f); if (i >= 0 && i < 8) System.arraycopy(galR[i], 0, backR, 0, 4); else java.util.Arrays.fill(backR, 0);
            backBm = th; backAt = System.currentTimeMillis() + delay; animUntil = backAt + 600; touchAt = System.currentTimeMillis(); kick(); } // touchAt: a dimmed bottom screen (15 s on the viewer) wakes for the landing, dimmed it draws once a second
        void drawBack(android.graphics.Canvas c, long ms) {
            android.graphics.Bitmap bm = backBm; if (bm == null) return; long t = ms - backAt; animUntil = Math.max(animUntil, ms + 40);
            if (t < 0) return; if (t >= 480) { backBm = null; return; }
            float W = getWidth(), bl = backR[0], bt = backR[1], br = backR[2], bb = backR[3];
            if (br <= bl) { bl = W / 2 - 150 * s; br = W / 2 + 150 * s; bt = 400 * s; bb = bt + 170 * s; }
            float[] big = fitIn(bm.getWidth(), bm.getHeight(), 540 * s, 400 * s), tile = fitIn(bm.getWidth(), bm.getHeight(), br - bl, bb - bt);
            float u = Math.min(1, t / 400f), e = backOut(u), cw = big[0] + (tile[0] - big[0]) * e, ch = big[1] + (tile[1] - big[1]) * e, y0 = -big[1] / 2 - 20 * s;
            float cx = W / 2 + ((bl + br) / 2 - W / 2) * e, cy = y0 + ((bt + bb) / 2 - y0) * e; int a = t > 400 ? (int) (255 * (1 - (t - 400) / 80f)) : 255;
            shotCard(c, bm, cx, cy, cw, ch, 16 * s, s, a, flyP);
        }
        final android.graphics.Paint flyP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
        // bottom half of the screenshot flight: a flash in the button, the card pops out of it (small overshoot), then speeds up off the top edge,
        // drifting to the middle so it comes into the top screen centred
        void drawFly(android.graphics.Canvas c, long ms) {
            android.graphics.Bitmap bm = flyBm; if (bm == null) return; long t = ms - flyAt;
            if (t >= FLY_UP) { flyBm = null; return; }
            animUntil = Math.max(animUntil, ms + 40);
            float bl = flyR[0], bt = flyR[1], br = flyR[2], bb = flyR[3], bx = (bl + br) / 2, by = (bt + bb) / 2, W = getWidth();
            if (br <= bl) { bl = W / 2 - 100 * s; br = W / 2 + 100 * s; bt = getHeight() - 200 * s; bb = bt + 70 * s; bx = W / 2; by = (bt + bb) / 2; }
            float[] sm0 = fitIn(bm.getWidth(), bm.getHeight(), br - bl, bb - bt), big = fitIn(bm.getWidth(), bm.getHeight(), 540 * s, 400 * s);
            float cx, cy, cw, ch, y1 = Math.min(by - 60 * s, getHeight() - big[1] / 2 - 30 * s), x1 = Math.max(big[0] / 2 + 30 * s, Math.min(W - big[0] / 2 - 30 * s, bx));
            if (t < FLY_POP) { float e = backOut(t / (float) FLY_POP); cw = sm0[0] + (big[0] - sm0[0]) * e; ch = sm0[1] + (big[1] - sm0[1]) * e; cx = bx + (x1 - bx) * e; cy = by + (y1 - by) * e; }
            else { float u = (t - FLY_POP) / (float) (FLY_UP - FLY_POP), e = u * u * u, d = u * u * (3 - 2 * u); // ease in: it accelerates away
                cw = big[0] * (1 + 0.08f * e); ch = big[1] * (1 + 0.08f * e); cx = x1 + (W / 2 - x1) * d; cy = y1 + (-ch / 2 - 40 * s - y1) * e; }
            float rk = Math.min(1, t / 360f); // a ring of light leaves the button
            if (rk < 1) { st.setColor(alpha(ACC, (1 - rk) * 0.8f)); st.setStrokeWidth(4 * s); float g = rk * 26 * s; c.drawRoundRect(bl - g, bt - g, br + g, bb + g, 22 * s + g, 22 * s + g, st); }
            shotCard(c, bm, cx, cy, cw, ch, 22 * s, s, 255, flyP);
            if (flyFlash && t < 220) { flyP.setColor(((int) (0xD0 * (1 - t / 220f)) << 24) | 0xFFFFFF); c.drawRoundRect(cx - cw / 2, cy - ch / 2, cx + cw / 2, cy + ch / 2, 22 * s, 22 * s, flyP); } // the capture flash, on the card
        }
        void reg(float l, float t, float r, float b, int id) { if (id == 5) { btn5[0] = l; btn5[1] = t + ty; btn5[2] = r; btn5[3] = b + ty; } else if (id >= 260 && id < 268) { float[] q = galR[id - 260]; q[0] = l; q[1] = t + ty; q[2] = r; q[3] = b + ty; } if (hn < hits.length) hits[hn++] = new float[]{l, t + ty, r, b + ty, id};
            long fa = System.currentTimeMillis() - flashAt; // v5.0: the tapped control flashes white and fades (every control registers here, so all get it)
            if (id == flashId && fa < 420 && cv != null) { float k = 1 - fa / 420f; p.setColor((int) (0x70 * k * k) << 24 | 0xFFFFFF); float g = (1 - k) * 6 * s; cv.drawRoundRect(l - g, t - g, r + g, b + g, 16 * s, 16 * s, p); } }
        android.graphics.Canvas cv; int flashId = -1; long flashAt, pageAt; int lastTab = -9, lastSub = -9, pageDir = 1; // press flash, page transition
        static void tick(Object ctx0) { new Thread(() -> { try { Object v = ctx0.getClass().getMethod("getSystemService", String.class).invoke(ctx0, "vibrator"); Class<?> ve = Class.forName("android.os.VibrationEffect");
            v.getClass().getMethod("vibrate", ve).invoke(v, ve.getMethod("createPredefined", int.class).invoke(null, 2)); } catch (Throwable t) { } }, "haptic").start(); } // EFFECT_TICK: a light click
        final long[] cur = new long[4], capK = new long[4]; String batt = "", watt = "", ram = "", ddr = ""; long btemp; double ramUse;
        final float[] barA = new float[4], capA = new float[4], numA = new float[4]; long animUntil, openAt; // bars and numbers ease to new values over 300 ms (60 fps only then)
        final android.graphics.Path path = new android.graphics.Path(); // reused: no allocation per frame
        final int[] tHist = new int[120]; int tN; // CPU temp, 1 sample/s: the THERMAL trend
        Dash(android.content.Context c, WindowManager wm) {
            super(c); this.wm = wm; accent();
            if (R4 == null) { // Inter + JetBrains Mono from the module (same as Thor Tuner); system fonts if missing
                R4 = font("InterVariable.ttf", 400); R6 = font("InterVariable.ttf", 600); R7 = font("InterVariable.ttf", 700);
                MONO = font("InterVariable.ttf", 500); MONOB = font("InterVariable.ttf", 700); // v5.5: numbers in Inter with tabular figures (tx/tw set "tnum"): aligned like a mono font, without the dated slashed zeros
            }
            p.setAntiAlias(true); st.setAntiAlias(true); st.setStyle(android.graphics.Paint.Style.STROKE);
            setOnTouchListener((v, e) -> { // buttons react on touch, act on release over the same button; all else is swallowed
                int a = e.getActionMasked(), b = hit(e.getX(), e.getY());
                if (a == 0) { touchAt = System.currentTimeMillis(); waking = dim; if (waking) { kick(); return true; } } // run() sees the fresh touch and restores the backlight // a tap on a dim screen only wakes it
                if (waking) return true;
                if (Deck.page > 0 && !vOn) return Deck.touch(this, e, a, b);
                if (vOn) try { if (vTouch(e, a, b)) return true; } catch (Throwable t) { vFail(t); return true; } // Top screen views: drawing/moving views, showing the buttons
                try { // sliders: follow the finger from touch-down to release
                    if (a == 0 && (b >= 130 && b <= 133 || b == 135 || b == 138 || b == 288)) drag = b;
                    if (drag >= 0 && (a == 0 || a == 2 || a == 1)) { slide(drag, e.getX(), a == 0); if (a == 1) { if (drag == 131 && Math.abs(e.getX() - dragX0) > 6 * s && volShown >= 0) slReq(1, volShown); drag = -1; } kick(); return true; } // where the finger let go always counts
                    if (a == 3) drag = -1;
                } catch (Throwable t) { drag = -1; log("slider touch: " + t); }
                if (a == 0) { pressed = b; kick(); }
                else if (a == 1) { if (b >= 0 && b == pressed) press(b); pressed = -1; kick(); }
                else if (a == 3) { pressed = -1; kick(); }
                return true;
            });
        }
        void kick() { ui.removeCallbacks(this); ui.post(this); }
        float dragX0, dragF0;
        void slide(int id, float ex, boolean down) { // relative: a finger anywhere on the card moves the value by how far it slides; a tap alone changes nothing
            if (slW <= 0) return; dragAt = System.currentTimeMillis();
            if (id == 135) { String pk = sPkg != null ? sPkg : vis[0]; if (pk == null) return;
                if (down) { double t0 = tdpOf(pk); tdpShown = (float) (t0 > 0 ? t0 : pwrEma > 0 ? Math.max(3, Math.min(15, pwrEma)) : 6); dragX0 = ex; dragF0 = tdpShown / 15f; return; }
                float f = Math.max(0.2f, Math.min(1, dragF0 + (ex - dragX0) / slW)), w = Math.round(f * 30) / 2f; // 3-15 W in 0.5 W steps
                if (w != tdpShown || tdpOf(pk) <= 0) { tdpShown = w; reqQ.add(new String[]{pk, "tdp", String.valueOf(w)}); } return; }
            if (id == 288) { String pk = sPkg != null ? sPkg : vis[0]; if (pk == null) return;
                if (down) { long lb = num(user.getProperty(pk + ".ledbri"), -1); ledShown2 = lb >= 0 ? (int) lb : ledPct(); dragX0 = ex; dragF0 = ledShown2 / 100f; return; }
                int v = Math.round(Math.max(0, Math.min(1, dragF0 + (ex - dragX0) / slW)) * 20) * 5; if (v != ledShown2 || user.getProperty(pk + ".ledbri") == null) { ledShown2 = v; reqQ.add(new String[]{pk, "ledbri", String.valueOf(v)}); } return; }
            if (id == 138) { boolean jn = "1".equals(bset("brij"));
                if (down) { int v = jn ? briShown : botShown < 0 ? 255 : botShown; dragX0 = ex; dragF0 = Math.min(1, Math.max(0, v) / 255f); return; }
                int v = Math.max(1, Math.round(Math.max(0, Math.min(1, dragF0 + (ex - dragX0) / slW)) * 255));
                if (jn) { if (v != briShown) { briShown = v; slReq(0, v); } } else if (v != botShown) { botShown = v; reqBot = v; } return; }
            if (down && id == 131) { int rv = volGet(false); if (rv >= 0) volShown = rv; } // the real volume, not the one last drawn: with an old 0 on screen, dragging to 0 looked like no change and the sound stayed on (2026-12-26)
            if (down) { int fm = fanMan(), v = id == 130 ? briShown : id == 131 ? volShown : id == 133 ? (fm >= 0 ? fm : fanPctOf(Math.max(0, fanWritten))) : satShown, mx = id == 130 ? 255 : id == 131 ? volMaxV : id == 133 ? 100 : 200;
                dragX0 = ex; dragF0 = v < 0 || mx <= 0 ? 0 : Math.min(1, v / (float) mx); if (id == 133) fanShown = v; return; }
            float f = Math.max(0, Math.min(1, dragF0 + (ex - dragX0) / slW));
            if (id == 130) { int v = Math.max(1, Math.round(f * 255)); if (v != briShown) { briShown = v; slReq(0, v); } } // 1: never fully black
            else if (id == 131) { int v = Math.round(f * volMaxV); if (v != volShown) { volShown = v; slReq(1, v); } }
            else if (id == 133) { int v = Math.round(f * 20) * 5; if (v != fanShown || fanMan() < 0) { fanShown = v; reqFan = v; } } // 0-100 % in 5 % steps
            else { int v = Math.round(f * 40) * 5; if (v != satShown) { satShown = v; slReq(2, v); } } // 0-200 % in 5 % steps
        }
        // 0 Close, 1 Hide, 2 tab, 3 Restart, 100-104 frame rate, 110-113 resolution, 120-129 frame generation, 240-246 CPU/GPU clocks, 247-250 cores/memory, 4-7 Pause/Screenshot/Clip/Guide, 130-133 brightness/volume/saturation/fan cards (drag), 134 fan Automatic, 135 power limit (drag), 136 power limit Off, 140-143 FPS cap, 170-195 controls + speaker sound, 200-219 screen filters, 150-153 game settings pages, 160-163 Adaptive HDR
        int hit(float x, float y) { for (int i = 0; i < hn; i++) { float[] h = hits[i]; if (x >= h[0] && x <= h[2] && y >= h[1] && y <= h[3]) return (int) h[4]; } return -1; }
        void press(int b) {
            flashId = b; flashAt = System.currentTimeMillis(); animUntil = flashAt + 440; if (ctx != null) tick(ctx);
            if (b == 350 || b == 351 || b >= 1000) { Deck.press(this, b); return; }
            if (b < 2) { dashButton(b == 0); return; }
            if (b == 2) { tab ^= 1; // Game settings pause the game while open (user 2026-12-11) and resume it when you go back
                if (tab == 1 && sPkg != null && !wantPause) { autoPause = true; requestPause(true, "Game settings opened"); } else if (tab == 0 && autoPause) requestPause(false, "left Game settings");
                return; }
            if (b == 7 || b >= 320 && b < 343) { vPress(b); return; } // Top screen views (work with or without a game)
            if (b >= 150 && b <= 157) { sub = b - 150; galView = null; return; }
            if (b >= 272 && b < 276) { final String f = galTopFor; if (f == null || galTopV == null) return; // v5.6 gallery buttons under a picture on the top screen
                if (b == 275 && System.currentTimeMillis() - galDelArm > 3000) { galDelArm = System.currentTimeMillis(); haptic(0); kick(); return; } // delete: two taps
                galDelArm = 0; Runnable gc = galTopClose; if (gc != null) gc.run(); // the picture goes so the share sheet / app it opens is seen
                final String cmd = b == 272 ? "share" : b == 273 ? "gopen" : b == 274 ? "gsetas" : "gdel";
                new Thread(() -> { String o = sh("sh " + M + "/tt.sh " + cmd + " " + f.replace(" ", "%20")).trim();
                    if (!o.equals("ok")) osd(o); else if (cmd.equals("gdel")) { galAt = 0; galThumbs.remove(f); osd("Deleted"); Dash d = dash; if (d != null) d.kick(); } }, "galact").start(); return; }
            if (b >= 260 && b < 268) { List<String> g = galFiles; if (b - 260 < g.size()) { String f = g.get(b - 260); if (f.endsWith(".mp4")) new Thread(() -> playClip(f)).start();
                else { android.graphics.Bitmap th = galThumbs.get(f); if (th == null || galTopV != null && f.equals(galTopFor)) { if (th == null) { galView = f; galLoad(f); } return; }
                    galTopFor = f; System.arraycopy(galR[b - 260], 0, flyR, 0, 4); flyFlash = false; flyBm = th; flyAt = System.currentTimeMillis(); animUntil = flyAt + FLY_UP + 100; kick(); // up out of its tile, then on into the top screen
                    ui.postDelayed(() -> galTop(th, f, true), FLY_UP - 70); } } return; }
            if (b == 269) { galView = null; return; }
            if (b == 268 || b == 270) { List<String> g = galFiles; int i = g.indexOf(galView), j = i + (b == 270 ? 1 : -1); while (j >= 0 && j < g.size() && g.get(j).endsWith(".mp4")) j += b == 270 ? 1 : -1;
                if (i >= 0 && j >= 0 && j < g.size()) { galView = g.get(j); galLoad(galView); } return; }
            if (b == 4) { boolean w = !wantPause; if (w) autoPause = false; requestPause(w, w ? "Pause button" : "Resume button"); return; }
            if (b == 5) { System.arraycopy(btn5, 0, flyFrom, 0, 4); shotFly = true; new Thread(ThorGov::screenshot, "shot").start(); return; } // straight away, not on the next governor tick
            if (b == 6) { if ("on".equals(user.getProperty("replay", "off"))) clipSave = true; else reqQ.add(new String[]{null, "replay", "on"}); return; }
            if (b == 134) { reqFan = -1; return; } // fan back to Automatic (works without a game too)
            if (b == 137 || b == 139) { String k = b == 137 ? "brij" : "bria"; boolean on = b == 139 ? briAuto() : "1".equals(bset(k)); reqQ.add(new String[]{sPkg, k, on ? "0" : "1"}); return; } // Join / Auto brightness (saved per game, or for outside games)
            String pkg = sPkg != null ? sPkg : vis[0]; if (pkg == null || isHome(pkg)) return;
            if (b == 3) reqRestart = pkg;
            else if (b >= 200 && b < 200 + FN.length) reqFlt = new String[]{pkg, FN[b - 200]};
            else if (b >= 284 && b <= 287) { String cur = user.getProperty(pkg + ".led"); boolean col = cur != null && cur.matches("[0-9a-fA-F]{6}");
                reqQ.add(new String[]{pkg, "led", b == 284 ? "off" : b == 285 ? "auto" : b == 287 ? "dark" : col ? cur : String.format("%06x", Dash.LC[0])}); }
            else if (b >= 290 && b < 290 + Dash.LC.length) reqQ.add(new String[]{pkg, "led", String.format("%06x", Dash.LC[b - 290])});
            else if (b == 283) { reqQ.add(new String[]{pkg, "ledbri", lbDefault(pkg)}); ledShown2 = -1; }
            else if (b == 136) reqQ.add(new String[]{pkg, "tdp", tdpOf(pkg) > 0 ? "off" : String.valueOf(pwrEma > 0 ? Math.round(Math.max(3, Math.min(15, pwrEma)) * 2) / 2.0 : 6)});
            else if (b >= 120 && b <= 123) reqQ.add(new String[]{pkg, "fg", FGV[b - 120]});
            else if (b >= 124 && b <= 126) reqQ.add(new String[]{pkg, "fgq", b == 124 ? "off" : FGQ[b - 124]});
            else if (b == 128 && fgDll() == null) note("Lossless Scaling: pick your Lossless.dll in the Thor Tuner app > Performance > Frame generation");
            else if (b >= 280 && b <= 282) reqQ.add(new String[]{pkg, "fghz", new String[]{"auto", "60", "120"}[b - 280]});
            else if (b >= 127 && b <= 129) reqQ.add(new String[]{pkg, "fge", new String[]{"off", "lsfg", "zerofg"}[b - 127]});
            else if (b == 119) new Thread(() -> { sh("magisk --sqlite \"REPLACE INTO settings (key,value) VALUES('zygisk',1)\""); log("Zygisk turned on from Thor Manager"); note("Zygisk on: restart the Thor to use frame generation"); }, "zyg").start();
            else if (b >= 170 && b <= 172) reqQ.add(new String[]{pkg, "pad", PADV[b - 170]});
            else if (b >= 240 && b <= 243) { String[] m = {"off", "cool", "max", "off"}; reqQ.add(new String[]{pkg, "perf", b == 243 ? "system" : "off"}); reqQ.add(new String[]{pkg, "cpu", m[b - 240]}); }
            else if (b >= 244 && b <= 246) { if ("system".equals(user.getProperty(pkg + ".perf"))) reqQ.add(new String[]{pkg, "perf", "off"}); reqQ.add(new String[]{pkg, "gpu", new String[]{"off", "cool", "max"}[b - 244]}); }
            else if (b == 247 || b == 248) reqQ.add(new String[]{pkg, "park", b == 248 ? "0" : "off"});
            else if (b == 249 || b == 250) reqQ.add(new String[]{pkg, "mem", b == 250 ? "0" : "off"});
            else if (b >= 173 && b <= 178) { String t = gget(pkg, "turbo", ""), n = TB_N[b - 173]; List<String> l = new ArrayList<>(); for (String x : t.split(",")) if (!x.isEmpty() && !x.equals(n)) l.add(x); if (!("," + t + ",").contains("," + n + ",")) l.add(n);
                StringBuilder sb = new StringBuilder(); for (String x : TB_N) if (l.contains(x)) sb.append(sb.length() > 0 ? "," : "").append(x); reqQ.add(new String[]{pkg, "turbo", sb.toString()}); }
            else if (b >= 180 && b <= 183) reqQ.add(new String[]{pkg, "gyro", GYV[b - 180]});
            else if (b == 184) reqQ.add(new String[]{pkg, "gyrol2", "1".equals(gget(pkg, "gyrol2", "0")) ? "off" : "1"});
            else if (b >= 186 && b <= 189) reqQ.add(new String[]{pkg, "xhair", XHV[b - 186]});
            else if (b == 190 || b == 191) reqQ.add(new String[]{null, "replay", b == 191 ? "on" : "off"});
            else if (b == 310 || b == 311) reqQ.add(new String[]{null, "shotbot", b == 311 ? "top" : "off"}); // left = Both screens (default, key removed), right = Top screen
            else if (b >= 192 && b <= 195) reqQ.add(new String[]{pkg, "audio", new String[]{"std", "bass", "voice", "night"}[b - 192]});
            else if (b >= 160 && b < 165) reqHdr = new String[]{pkg, HDRU[b - 160]};
            else if (b >= 100 && b <= 104) { int o = b - 100; // frame rate: Hz (live) and the fps cap (next launch) together
                if (!FR_FPS[o].equals(user.getProperty(pkg + ".fps", "off"))) reqQ.add(new String[]{pkg, "fps", FR_FPS[o]});
                String hv = FR_HZ[o]; if (sPkg != null) reqHz = hv.equals("auto") ? AUTO : Integer.parseInt(hv); else reqCfg = new String[]{pkg, "hz", hv}; }
            else if (b >= 100 && b < 130) { int r = (b - 100) / 10, o = (b - 100) % 10;
                if (r == 0) { if (sPkg != null) reqHz = o == 0 ? AUTO : Integer.parseInt(SV[0][o]); else reqCfg = new String[]{pkg, "hz", SV[0][o]}; }
                else reqCfg = new String[]{pkg, SK[r], SV[r][o]}; }
        }
        void gone() { if (gone) return; gone = true; vDrop(); Runnable gc = galTopClose; if (gc != null) gc.run(); if (autoPause && wantPause) requestPause(false, "Thor Manager closed"); if (dim) { dim = false; backlight(false); } ui.removeCallbacks(this); try { wm.removeView(this); } catch (Throwable t) {} if (dash == this) dash = null; }
        public void run() {
            if (gone) return;
            long ms = System.currentTimeMillis(); boolean fast = false;
            float want = dashOn ? 1 : 0;
            boolean d = dashOn && !vOn && ms - touchAt > 15000; // untouched 15 s: dim (OLED burn-in, heat); a tap brings it back. Never over Top screen views: they're there to be watched
            if (d != dim) { dim = d; backlight(d); }
            else if (dim && num(read(BL), BL_LOW) > BL_LOW) backlight(true); // Android re-applied the brightness: dim again
            if (open != want) { if (open == 0 && want == 1) openAt = ms; open = want > open ? Math.min(1, open + 0.12f) : Math.max(0, open - 0.16f); setAlpha(1 - (1 - open) * (1 - open)); fast = true; }
            if (!dashOn && open <= 0) { gone(); return; }
            float vt = vOn ? 1 : 0; // Thor Manager <-> Top screen views: a 180 ms cross-fade
            if (vMixV != vt) { vMixV = vt > vMixV ? Math.min(1, vMixV + 0.09f) : Math.max(0, vMixV - 0.09f); fast = true; if (vMixV == 0) vDirty = true; }
            if (!vEdit && !vArr && ms - vLoadAt > 500) { vLoadAt = ms; vLoad(); } // the game (or the emulator's game) changed: its own views
            vCheck();
            if (ms - dataAt >= 900) { refresh(); dataAt = ms; } // values jump once a second: easing them ran 60 fps most of the time in games (~20% of a core)
            if (!dim && (ms < animUntil || ms - actAt < 360 || ms - openAt < 450)) fast = true; // 60 fps only while something moves
            invalidate();
            // steady state: 1 frame/s, aligned to the second so the clock and cursor blink stay in step; 60 fps only while fading
            long dl = fast ? 16 : dim ? 5000 - ms % 1000 : ms - touchAt < 4000 ? 250 : 1000 - ms % 1000; // just touched: 4 frames/s so taps show at once; idle: 1/s; dimmed: 1 per 5 s // dim (~1.5% backlight): a frame per 5 s
            if (vOn && !vEdit && vCtlAt > 0 && ms < vCtlAt + 4000) dl = Math.min(dl, Math.max(16, vCtlAt + 4000 - ms)); // wake when the views' buttons are due to go
            nextRunAt = ms + dl; ui.postDelayed(this, dl);
        }
        boolean refresh() { // sysfs reads only here, not per animation frame; true = a clock or cap moved (animate)
            boolean moved = false;
            for (int i = 0; i < 4 && i < doms.size(); i++) { Dom d = doms.get(i); long c0 = cur[i], k0 = capK[i]; cur[i] = d.gpu ? num(read(KGSL + "gpuclk"), 0) / 1000000 : num(read(CPUF + d.name.substring(3) + "/scaling_cur_freq"), 0) / 1000;
                // the limit the kernel enforces, read with the clock: the two always agree
                capK[i] = kcapMhz(d);
                if (k0 != capK[i] || Math.abs(c0 - cur[i]) * (d.gpu ? 1e6 : 1e3) > d.f[d.top] * 0.06) moved = true; } // small wobble: just redraw, no animation
            tHist[tN++ % tHist.length] = Math.max(cpuT, gpuT); // the hottest, as the TEMPERATURE tile shows
            if (tab == 1 && drag < 0 && System.currentTimeMillis() - dragAt > 1500) { // show the real values (volume keys, Android, heat dim)
                try { int b = briGet(); if (b >= 0) briShown = b; botShown = botLevel(); int vm = volGet(true); if (vm > 0) volMaxV = vm; int v = volGet(false); if (v >= 0) volShown = v; if (satCur < 0) satCur = satDef(); satShown = satCur; } catch (Throwable t) {}
            }
            if (n++ % 2 == 0) {
                String b = "/sys/class/power_supply/battery/";
                String chg = read(b + "status"); // + = charging (the figure is then charge power, not what the Thor draws), - = on battery
                batt = num(read(b + "capacity"), 0) + "%" + battLeft(chg, num(read(b + "charge_counter"), -1), num(read(b + "charge_full"), -1), Math.abs(num(read(b + "current_now"), 0))); lastLeft = batt.substring(batt.indexOf('%') + 1); lastLeftAt = System.currentTimeMillis();
                watt = pwrZero >= 120 ? "n/a W" : (chg != null && chg.startsWith("Charging") ? "+" : chg != null && chg.startsWith("Full") ? "" : "−") + String.format("%.1f W", Math.abs(num(read(b + "current_now"), 0) * (double) num(read(b + "voltage_now"), 0)) / 1e12);
                btemp = num(read(b + "temp"), 0) / 10;
                // used / installed: MemTotal (~15 GB) leaves out kernel/firmware reserves, so the total rounds up to the 2 GB chip size (16)
                long[] m = memInfo(); ramUse = m[0] > 0 ? 100.0 * (m[0] - m[1]) / m[0] : 0;
                ram = String.format("%.1f/%d GB", (m[0] - m[1]) / 1048576.0, (int) Math.ceil(m[0] / 1048576.0 / 2) * 2);
                ddr = num(read("/sys/devices/system/cpu/bus_dcvs/DDR/cur_freq"), 0) / 1000 + (ddrLvl > 0 ? "+" : "") + " MHz"; // + = our floor is up
            }
            return moved;
        }
        void face(android.graphics.Typeface tf) { p.setTypeface(tf); p.setFontFeatureSettings(tf == MONO || tf == MONOB ? "tnum, cv11, ss03" : "cv11, ss03"); }
        float tx(android.graphics.Canvas c, String t, float x, float y, float size, int col, android.graphics.Typeface tf) { face(tf); p.setTextSize(size * s); p.setColor(col); c.drawText(t, x, y, p); return p.measureText(t); }
        float tw(String t, float size, android.graphics.Typeface tf) { face(tf); p.setTextSize(size * s); return p.measureText(t); }
        float txR(android.graphics.Canvas c, String t, float r, float y, float size, int col, android.graphics.Typeface tf) { float w = tw(t, size, tf); tx(c, t, r - w, y, size, col, tf); return w; }
        String fit(String t, float size, android.graphics.Typeface tf, float max) { if (tw(t, size, tf) <= max) return t; while (t.length() > 1 && tw(t + "\u2026", size, tf) > max) t = t.substring(0, t.length() - 1); return t + "\u2026"; }
        // v5.5 motion: a pressed control sinks 4% and springs back; colours blend with a spring instead of switching
        float sink(int id) { return spring(20000 + id, pressed == id ? 960 : 1000) / 1000f; }
        void pushPress(android.graphics.Canvas c, int id, float l, float t, float r, float b) { float k = sink(id); c.save(); c.scale(k, k, (l + r) / 2, (t + b) / 2); }
        static int mix(int a, int b, float k) { k = Math.max(0, Math.min(1, k));
            int aa = a >>> 24, ar = a >> 16 & 255, ag = a >> 8 & 255, ab = a & 255, ba = b >>> 24, br = b >> 16 & 255, bg = b >> 8 & 255, bb = b & 255;
            return Math.round(aa + (ba - aa) * k) << 24 | Math.round(ar + (br - ar) * k) << 16 | Math.round(ag + (bg - ag) * k) << 8 | Math.round(ab + (bb - ab) * k); }
        static int alpha(int col, float a) { return Math.round((col >>> 24) * Math.max(0, Math.min(1, a))) << 24 | col & 0xFFFFFF; }
        static final int TONAL = S2, TONAL_DOWN = S3;
        // light from above: a hairline on the top edge that fades out down the corners
        void lit(android.graphics.Canvas c, float l, float t, float r, float b, float rad) {
            long k = -1 - (long) t; android.graphics.Shader sh = cardSh.get(k);
            if (sh == null) cardSh.put(k, sh = new android.graphics.LinearGradient(0, t, 0, t + 16 * s, 0x24FFFFFF, 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP));
            st.setColor(0xFFFFFFFF); st.setShader(sh); st.setStrokeWidth(1.5f * s); c.drawRoundRect(l + 0.75f * s, t + 0.75f * s, r - 0.75f * s, b - 0.75f * s, rad * s, rad * s, st); st.setShader(null); }
        // the mark, as in the app: the bolt as a solid piece on a dark plate, turned 34 degrees, its edge in shade; it turns into place when Thor Manager opens
        static final float[] BOLT = {13, 2.5f, 5.5f, 13.5f, 11, 13.5f, 10, 21.5f, 18.5f, 10, 12.5f, 10};
        void mark(android.graphics.Canvas c, float x, float y, float z, float turn) {
            rr(c, x, y, x + z, y + z, z * 0.29f / s, 0xFF1A1A1C, 0); lit(c, x, y, x + z, y + z, z * 0.29f / s);
            double a = Math.toRadians(-34 - 180 * turn); float cs = (float) Math.cos(a), sn = (float) Math.sin(a), u = z * 0.74f / 24, cx = x + z / 2, cy = y + z / 2, d = z * 0.026f;
            for (int q = 0; q < 9; q++) { int i = cs >= 0 ? q : 8 - q; float ox = cx + (i - 4) * d * sn, oy = cy - (i - 4) * d * 0.28f; path.reset();
                for (int k = 0; k < 12; k += 2) { float px = ox + (BOLT[k] - 12) * u * cs, py = oy + (BOLT[k + 1] - 12) * u; if (k == 0) path.moveTo(px, py); else path.lineTo(px, py); }
                path.close(); p.setColor(i == (cs >= 0 ? 8 : 0) ? ACC : mix(0xFF000000, ACC, 0.28f + 0.03f * q)); c.drawPath(path, p); } }
        // a filled toggle pill: grey off, accent on, the colour springs between them; returns its left edge
        float toggle(android.graphics.Canvas c, float r, float t, float b, String label, boolean on, int id) {
            float k = spring(30000 + id, on ? 1000 : 0) / 1000f, w = tw(label, 21, R7) + 44 * s, l = r - w;
            pushPress(c, id, l, t, r, b); rr(c, l, t, r, b, (b - t) / 2 / s, mix(S3, ACC, k), 0);
            tx(c, label, l + 22 * s, (t + b) / 2 + 7.5f * s, 21, mix(WHITE, INK, k), R7); c.restore();
            reg(l - 8 * s, t - 10 * s, r + 8 * s, b + 10 * s, id); return l; }
        // a modern slider: thick rounded track, accent fill that springs to new values (follows the finger exactly while dragged),
        // white knob with a soft halo that grows while held. auto = a live value, not a setting: grey fill, hollow knob
        void slider(android.graphics.Canvas c, int id, float x, float w, float y, float f, boolean auto) {
            boolean act = drag == id; float fv = act ? f : spring(40000 + id, f * 1000) / 1000f, ka = spring(50000 + id, act ? 1000 : 0) / 1000f;
            fv = Math.max(0, Math.min(1, fv)); float h = 7 * s, kx = x + fv * w;
            rr(c, x, y - h, x + w, y + h, 7, S3, 0);
            if (fv > 0.004f) rr(c, x, y - h, Math.max(x + 2 * h, kx), y + h, 7, auto ? 0xFF6E6E6E : ACC, 0);
            float kr = (16 + 5 * ka) * s;
            if (ka > 0.01f) { p.setColor(alpha(auto ? 0xFF8A8A8A : ACC, 0.22f * ka)); c.drawCircle(kx, y, kr + 16 * s * ka, p); }
            p.setColor(0x66000000); c.drawCircle(kx, y + 2 * s, kr + 2 * s, p);
            if (auto) { p.setColor(0xFF1E1E1E); c.drawCircle(kx, y, kr, p); st.setColor(0xFF9A9A9A); st.setStrokeWidth(3.5f * s); c.drawCircle(kx, y, kr - 1.75f * s, st); }
            else { p.setColor(0xFF151515); c.drawCircle(kx, y, kr + 3.5f * s, p); p.setColor(WHITE); c.drawCircle(kx, y, kr, p); } } // dark cut-out ring: the knob stays separate from a white fill
        // a picker tile (filters, colours): filled, sinks when pressed, the selection ring fades in/out; caller draws the content, then c.restore()
        void tileBg(android.graphics.Canvas c, float l, float t, float r, float b, int id, boolean on) {
            pushPress(c, id, l, t, r, b); float k = spring(70000 + id, on ? 1000 : 0) / 1000f;
            rr(c, l, t, r, b, 18, pressed == id ? TONAL_DOWN : S2, 0); lit(c, l, t, r, b, 18);
            if (k > 0.01f) { st.setColor(alpha(ACC, k)); st.setStrokeWidth(3.5f * s); c.drawRoundRect(l + 1.75f * s, t + 1.75f * s, r - 1.75f * s, b - 1.75f * s, 16.5f * s, 16.5f * s, st); } }
        // every accent pill and button goes through here: anything tall enough gets the sheen
        void rr(android.graphics.Canvas c, float l, float t, float r, float b, float rad, int fill, int line) {
            if (fill == ACC && line == 0 && b - t > 30 * s && r - l > 30 * s) { sheen(c, l, t, r, b, rad); return; }
            p.setColor(fill); c.drawRoundRect(l, t, r, b, rad * s, rad * s, p);
            if (line != 0) { st.setColor(line); st.setStrokeWidth(1.5f * s); c.drawRoundRect(l, t, r, b, rad * s, rad * s, st); }
        }
        // tool icons: p pause bars, r resume (play), c camera, o record (filled red while instant replay records)
        void tool(android.graphics.Canvas c, char k, float cx, float cy, float w, int col, boolean live) {
            p.setColor(col); st.setColor(col); st.setStrokeWidth(2.4f * s); float h = w / 2;
            if (k == 'p') { c.drawRoundRect(cx - h * 0.7f, cy - h * 0.8f, cx - h * 0.2f, cy + h * 0.8f, 2 * s, 2 * s, p); c.drawRoundRect(cx + h * 0.2f, cy - h * 0.8f, cx + h * 0.7f, cy + h * 0.8f, 2 * s, 2 * s, p); }
            else if (k == 'r') { path.reset(); path.moveTo(cx - h * 0.55f, cy - h * 0.8f); path.lineTo(cx + h * 0.8f, cy); path.lineTo(cx - h * 0.55f, cy + h * 0.8f); path.close(); c.drawPath(path, p); }
            else if (k == 'c') { c.drawRoundRect(cx - h, cy - h * 0.6f, cx + h, cy + h * 0.75f, 4 * s, 4 * s, st); c.drawCircle(cx, cy + h * 0.08f, h * 0.36f, st); c.drawRect(cx - h * 0.35f, cy - h * 0.82f, cx + h * 0.35f, cy - h * 0.6f, p); }
            else if (k == 'v') { c.drawRoundRect(cx - h, cy - h * 0.7f, cx + h, cy + h * 0.7f, 4 * s, 4 * s, st); c.drawRoundRect(cx + h * 0.05f, cy + h * 0.02f, cx + h * 0.72f, cy + h * 0.45f, 2 * s, 2 * s, p); } // picture in picture: a part of the top screen
            else { if (live) { p.setColor(HOT); c.drawCircle(cx, cy, h * 0.5f, p); } st.setColor(live ? HOT : col); c.drawCircle(cx, cy, h * 0.82f, st); }
        }
        // a soft pool of light in a surface's top left corner; col = a state's colour or white. Made once per place and colour
        void pool(android.graphics.Canvas c, float l, float t, float r, float b, float rad, int col, int a) {
            long k = 1L << 62 | (long) l << 48 | (long) t << 36 | (long) a << 24 | col & 0xFFFFFFL; android.graphics.Shader sh = cardSh.get(k);
            if (sh == null) { if (cardSh.size() > 400) cardSh.clear(); // state colours blend: never let them pile up
                cardSh.put(k, sh = new android.graphics.RadialGradient(l + (r - l) * 0.22f, t - 10 * s, Math.min(r - l, 520 * s) * 0.75f, new int[]{a << 24 | col & 0xFFFFFF, col & 0xFFFFFF}, null, android.graphics.Shader.TileMode.CLAMP)); }
            p.setColor(0xFF000000); p.setShader(sh); c.drawRoundRect(l, t, r, b, rad * s, rad * s, p); p.setShader(null); }
        // an accent surface: lighter on top, a shade darker at the bottom
        void sheen(android.graphics.Canvas c, float l, float t, float r, float b, float rad) {
            long k = 1L << 59 | (long) t << 36 | (long) (b - t) << 24 | ACC & 0xFFFFFFL; android.graphics.Shader sh = cardSh.get(k);
            if (sh == null) cardSh.put(k, sh = new android.graphics.LinearGradient(0, t, 0, b, new int[]{mix(ACC, 0xFFFFFFFF, 0.3f), ACC, mix(ACC, 0xFF000000, 0.2f)}, new float[]{0, 0.45f, 1}, android.graphics.Shader.TileMode.CLAMP));
            p.setColor(0xFF000000); p.setShader(sh); c.drawRoundRect(l, t, r, b, rad * s, rad * s, p); p.setShader(null); }
        // a raised button
        void raised(android.graphics.Canvas c, float l, float t, float r, float b, float rad, boolean down) {
            long k = (down ? 3L : 2L) << 57 | (long) t << 36 | (long) (b - t) << 24; android.graphics.Shader sh = cardSh.get(k);
            if (sh == null) cardSh.put(k, sh = new android.graphics.LinearGradient(0, t, 0, b, down ? 0xFF1B1B1E : 0xFF2A2A2E, down ? 0xFF242428 : 0xFF17171A, android.graphics.Shader.TileMode.CLAMP));
            p.setColor(0xFF000000); p.setShader(sh); c.drawRoundRect(l, t, r, b, rad * s, rad * s, p); p.setShader(null); lit(c, l, t, r, b, rad); }
        // a big reading: the figure gives off a little of its own colour
        float big(android.graphics.Canvas c, String t, float x, float y, float size, int col) {
            if (dim) return tx(c, t, x, y, size, col, MONOB); p.setShadowLayer(22 * s, 0, 0, 0x66000000 | col & 0xFFFFFF); float w = tx(c, t, x, y, size, col, MONOB); p.setShadowLayer(0, 0, 0, 0); return w; }
        void card(android.graphics.Canvas c, float l, float t, float r, float b, String title) { panel(c, l, t, r, b, 24);
            sheen(c, l + 20 * s, t + 19 * s, l + 25 * s, t + 37 * s, 2.5f); tx(c, title, l + 35 * s, t + 35 * s, 21, WHITE, R6); }
        void panel(android.graphics.Canvas c, float l, float t, float r, float b, float rad) { // every raised card
            long gk = (long) t << 20 | (long) b; android.graphics.Shader sh0 = cardSh.get(gk);
            if (sh0 == null) { sh0 = new android.graphics.LinearGradient(0, t, 0, b, 0xFF19191C, 0xFF0C0C0E, android.graphics.Shader.TileMode.CLAMP); cardSh.put(gk, sh0); }
            p.setColor(0xFF000000); p.setShader(sh0); c.drawRoundRect(l, t, r, b, rad * s, rad * s, p); p.setShader(null); pool(c, l, t, r, b, rad, 0xFFFFFFFF, 0x16); lit(c, l, t, r, b, rad);
        }
        float chip(android.graphics.Canvas c, float r, float y, String label, String val, int vc) { return chip(c, r, y, label, val, vc, 17); }
        float chip(android.graphics.Canvas c, float r, float y, String label, String val, int vc, float fs) { // pill, right-aligned at r; returns its left edge
            float lw = label.isEmpty() ? 0 : tw(label + " ", fs, R4), vw = tw(val, fs, R6), l = r - lw - vw - 30 * s, h = fs * 1.05f;
            rr(c, l, y - h * 1.45f * s, r, y + h * 0.65f * s, 22, S1, 0);
            if (lw > 0) tx(c, label + " ", l + 15 * s, y, fs, DIM, R4);
            tx(c, val, l + 15 * s + lw, y, fs, vc, R6);
            return l;
        }
        void seg(android.graphics.Canvas c, float l, float t, float r, float b, float y, String txt, boolean on, int id) {
            reg(l, t, r, b, id); boolean down = pressed == id; pushPress(c, id, l, t, r, b);
            if (on) sheen(c, l, t, r, b, 20); else raised(c, l, t, r, b, 20, down);
            float w = tw(txt, 24, R7); tx(c, txt, (l + r) / 2 - w / 2, y, 24, on ? INK : WHITE, R7); c.restore();
        }
        // GAME SETTINGS (redesign 2026-12-11): three pages behind a segmented control, every target at least ~100 px (6 mm on the 420 ppi
        // bottom screen; the old 44-58 px rows were hard to hit). Performance + Filter need a game; Screen & sound works without one.
        int sub = -1; // 0 performance, 1 picture, 2 controls, 3 sound, 4 power & fan, 5 capture; -1 = pick on first draw
        static final String[] SUBS = {"Performance", "Display", "Controls", "Audio", "Power", "Capture", "Gallery", "Lights"};
        static final int[] ORD = {0, 1, 7, 2, 3, 4, 5, 6}; // tab order on screen; page numbers stay (tt_dashtab, ids 150+page)
        static int slotOf(int page) { for (int j = 0; j < ORD.length; j++) if (ORD[j] == page) return j; return 0; }
        static final String[][] SUBL = {{"60 or 120 by game", "60 fps cap", "120 fps cap"}, {"Native", "Faster", "Much faster", "Fastest"}, {"Coolest smooth", "Full power", "AYN's own mode"}};
        static final String[] FD = {"No filter", "Stronger colour and a touch more contrast", "Scanlines, slot mask and vignette, colour boosted to make up for the lines",
            "Sharp scanlines only", "Handheld pixel grid, slightly softer colour", "Original Game Boy green with a dot-matrix grid", "Warm, soft contrast, darker edges",
            "Less blue for night play", "Black and white", "Old-photo brown"};
        static String fd(String f) { switch (f) {
            case "aperture": return "Trinitron-style vertical aperture grille with faint scanlines";
            case "shadow": return "Shadow mask: staggered phosphor dots like a consumer CRT";
            case "softcrt": return "Light, soft scanlines and a gentle vignette";
            case "vhs": return "Washed-out tape look: lifted blacks, soft warm colour, faint lines";
            case "dot": return "Round handheld dots with wide gaps";
            case "pocket": return "Game Boy Pocket: grey-olive screen with a dot grid";
            case "gblight": return "Game Boy Light: teal backlit screen with a dot grid";
            case "gba": return "Game Boy Advance LCD colour (Pokefan531)";
            case "nds": return "Original DS LCD colour (Pokefan531)";
            case "psp": return "PSP 1000/2000 LCD colour (Pokefan531)";
        } int i = Arrays.asList("off", "vivid", "crt", "scan", "lcd", "gb", "film", "warm", "bw", "sepia").indexOf(f); return i >= 0 ? FD[i] : ""; }
        void gameTab(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            if (sub < 0) sub = game ? 0 : 1;
            int n = SUBS.length; float t0 = 84 * s, b0 = 160 * s, in = 6 * s, tf = 21, sum = 0;
            for (String nm : SUBS) sum += tw(nm, tf, R7);
            float pad = (R - L - sum) / n; float[] tl = new float[n + 1]; tl[0] = L; for (int j = 0; j < n; j++) tl[j + 1] = tl[j] + tw(SUBS[ORD[j]], tf, R7) + pad;
            rr(c, L, t0, R, b0, 38, TRACK, 0); // segmented control: one track, the open page's pill slides (spring)
            int cur = slotOf(Math.max(0, sub)); float px = spring(-1, tl[cur]), pw = spring(-2, tl[cur + 1] - tl[cur]);
            for (int j = 0; j < n; j++) { int i = ORD[j]; if (pressed == 150 + i && i != sub) rr(c, tl[j] + in, t0 + in, tl[j + 1] - in, b0 - in, 32, SEG_DOWN, 0); }
            rr(c, px + in, t0 + in, px + pw - in, b0 - in, 32, ACC, 0);
            for (int j = 0; j < n; j++) { int i = ORD[j];
                float l = tl[j], sw = tl[j + 1] - l, k = 1 - Math.min(1, Math.abs(px - l) / sw); // label colour follows the sliding pill
                String nm = SUBS[i]; tx(c, nm, l + sw / 2 - tw(nm, tf, R7) / 2, (t0 + b0) / 2 + tf * 0.36f * s, tf, mix(DIM, INK, k), R7); reg(l, t0, l + sw, b0, 150 + i);
            }
            if (sub == 6) { galleryPage(c, L, R, pkg, game); return; }
            if ((sub == 0 || sub == 2) && !game) { String m = sub == 0 ? "Open a game to set its performance" : "Open a game to set its controls"; tx(c, m, (L + R) / 2 - tw(m, 28, R6) / 2, 500 * s, 28, MUTE, R6); return; }
            switch (sub) { case 0: perfPage(c, L, R, pkg); break; case 1: picturePage(c, L, R, pkg, game); break; case 2: controlsPage(c, L, R, pkg); break;
                case 3: soundPage(c, L, R, pkg, game); break; case 4: powerPage(c, L, R, pkg, game); break; case 7: lightsPage(c, L, R, pkg, game); break; default: capturePage(c, L, R, game); }
        }
        // one short line under a row: what it does and what we recommend
        void rowNote(android.graphics.Canvas c, float L, float R, float y, String t) { tx(c, fit(t, 18, R4, R - L - 8 * s), L + 4 * s, y + 140 * s, 18, DIM, R4); }
        void rowHead(android.graphics.Canvas c, float L, float R, float y, String title, String hint, int hc) { rowHead(c, L, R, y, title, hint, hc, false); }
        void rowHead(android.graphics.Canvas c, float L, float R, float y, String title, String hint, int hc, boolean dim) {
            tx(c, title, L + 6 * s, y, 24, dim ? MUTE : WHITE, R7);
            if (hint != null && !hint.isEmpty()) txR(c, fit(hint, 18, R4, R - L - tw(title, 24, R7) - 40 * s), R - 6 * s, y, 18, hc, R4); }
        // one row of big choice buttons: title + hint, then n buttons (main + small line); on[o] = lit
        static final int TRACK = S1, SEG_DOWN = S3, DIVIDE = S3;
        boolean rowDim; // next choiceRow drawn greyed out, no taps (e.g. frame generation that can't run in this game)
        boolean[] segOff; // next choiceRow: these choices greyed out, no taps (frame rate while frame generation runs)
        void choiceRow(android.graphics.Canvas c, float L, float R, float y, String title, String hint, int hc, String[] mains, String[] subs, boolean[] on, int id0) {
            boolean dim = rowDim; rowDim = false; boolean[] so = segOff; segOff = null;
            if (title != null) rowHead(c, L, R, y + 22 * s, title, hint, dim ? MUTE : hc, dim);
            int n = mains.length, cnt = 0, sel = -1; float t = y + 36 * s, b = y + 100 * s, bw = (R - L) / n, in = 5 * s;
            for (int o = 0; o < n; o++) if (on[o]) { cnt++; sel = o; }
            if (dim) rr(c, L, t, R, b, 22, 0xFF0C0C0C, 0); else panel(c, L, t, R, b, 22);
            float px = cnt == 1 ? spring(id0, L + sel * bw) : -1; // one choice lit: the pill slides there (spring)
            for (int o = 0; o < n; o++) { float l = L + o * bw; // pressed segment, then dividers that don't touch the pill
                if (!dim && !(so != null && so[o]) && pressed == id0 + o && !(cnt == 1 && o == sel)) rr(c, l + in, t + in, l + bw - in, b - in, 16, SEG_DOWN, 0);
                if (o > 0 && !(on[o] || on[o - 1]) && (cnt != 1 || Math.abs(px - l) > bw * 0.6 && Math.abs(px + bw - l) > bw * 0.6)) { p.setColor(DIVIDE); c.drawRect(l - s, t + 18 * s, l + s, b - 18 * s, p); } }
            int pill = dim ? S3 : ACC;
            if (cnt == 1) rr(c, px + in, t + in, px + bw - in, b - in, 16, pill, 0); else for (int o = 0; o < n; o++) if (on[o]) { float l = L + o * bw; rr(c, l + in, t + in, l + bw - in, b - in, 16, pill, 0); }
            for (int o = 0; o < n; o++) {
                float l = L + o * bw; int id = id0 + o; boolean lit = !dim && (cnt == 1 ? Math.abs(px - l) < bw / 2 : on[o]);
                float k = dim ? 0 : cnt == 1 ? 1 - Math.min(1, Math.abs(px - l) / bw) : on[o] ? 1 : 0; // text colour follows the sliding pill
                boolean two = subs != null && subs[o] != null && !subs[o].isEmpty();
                boolean x = so != null && so[o] && !lit;
                int mc = dim || x ? MUTE : mix(WHITE, INK, k), sc = dim || x ? 0xFF3A3A3A : mix(DIM, INK == 0xFF000000 ? 0xFF4A4A4A : 0xFFDDDDDD, k);
                String mn = fit(mains[o], 24, R7, bw - 20 * s); tx(c, mn, l + bw / 2 - tw(mn, 24, R7) / 2, two ? t + 30 * s : (t + b) / 2 + 8 * s, 24, mc, R7);
                if (two) { String sl = fit(subs[o], 16, R4, bw - 20 * s); tx(c, sl, l + bw / 2 - tw(sl, 16, R4) / 2, t + 51 * s, 16, sc, R4); }
                if (!dim && !x) reg(l, t, l + bw, b, id);
            }
        }
        static boolean[] one(int n, int sel) { boolean[] b = new boolean[n]; if (sel >= 0 && sel < n) b[sel] = true; return b; }
        // Frame rate = screen rate + Android's fps cap as one choice: Auto, 30 (60 Hz + cap), 40 (120 Hz + cap), 60 Hz, 120 Hz
        static final String[] FR_HZ = {"auto", "60", "120", "60", "120"}, FR_FPS = {"off", "30", "40", "off", "off"};
        static int frSel(String pkg) { String f = user.getProperty(pkg + ".fps", "off"), g = user.getProperty(pkg + ".fg", "off"), h = "off".equals(g) || g.equals(fgRun(pkg)) || fgWhy(pkg) != null ? ug(pkg, "hz") : hzPref(baseKey(pkg) + "#fg" + g); return "30".equals(f) ? 1 : "40".equals(f) ? 2 : "60".equals(h) ? 3 : "120".equals(h) ? 4 : 0; } // frame generation picked: show the Hz it set
        void perfPage(android.graphics.Canvas c, float L, float R, String pkg) {
            String now = cfgStr(pkg), was = launchedCfg.get(pkg); boolean pend = pkg.equals(sPkg) && was != null && !was.equals(now);
            String rh = pend ? "Changed: tap Restart below to apply" : "Applies when the game starts"; int rc = pend ? ORANGE : OK;
            int fs = frSel(pkg);
            String fgS = user.getProperty(pkg + ".fg", "off"); boolean fgOn = !"off".equals(fgS) && fgWhy(pkg) == null;
            int gb = fgBase(pkg), fgm = (int) num(fgS, 1); // game fps and multiplier: every number below comes from these
            String fh = pend && (fs == 1 || fs == 2 || was.contains("fps cap")) ? "Changed: tap Restart below to apply" : fs == 1 || fs == 2 ? "Cap applies when the game starts" : "Live, the screen rate is the cap";
            // Autopilot (v5.0, user 2026-12-11): everything on Auto = the governor decides in real time; each row can be taken over
            // Smoothness: frame rate, frame generation, its quality and engine together (user 2026-12-12); frame generation runs at 120 Hz, so the other rates grey out
            if (fgOn) { segOff = new boolean[]{true, true, true, true, false};
                choiceRow(c, L, R, 172 * s, "Frame rate", (gb > 0 ? "Game " + gb + " fps x" + fgm + " = " + Math.min(120, gb * fgm) + " fps" : fgm + "x frame generation") + " at 120 Hz", gb > 0 && gb * fgm < 110 ? ORANGE : OK, new String[]{"Auto", "30", "40", "60", "120"},
                    new String[]{"Off with frame gen", "Off with frame gen", "Off with frame gen", "Off with frame gen", "Frame gen"}, one(5, 4), 100); }
            else choiceRow(c, L, R, 172 * s, "Frame rate", fh, fh.startsWith("Changed") ? ORANGE : OK, new String[]{"Auto", "30", "40", "60", "120"},
                new String[]{"60 or 120 by game", "Longest battery", "Even, at 120 Hz", "60 Hz screen", "120 Hz screen"}, one(5, fs), 100);
            { String v = ug(pkg, "res"); boolean[] on = new boolean[SV[1].length]; for (int o = 0; o < on.length; o++) on[o] = SV[1][o].equals(v);
              boolean rp = pend && !was.startsWith(now.substring(0, now.indexOf('p') + 1)); // only a resolution change needs the restart note here
              choiceRow(c, L, R, 742 * s, "Render resolution", rp ? rh : "Applies when the game starts", rp ? rc : OK, SL[1], SUBL[1], on, 110); }
            boolean live = pkg.equals(sPkg), ayn = "system".equals(user.getProperty(pkg + ".perf")), emu = !ayn && EMU.matcher(pkg).find() && "auto".equals(cpuMode(pkg)); String cm = cpuMode(pkg), gm = gpuMode(pkg);
            int ci = ayn ? 3 : Math.max(0, Arrays.asList("auto", "cool", "max").indexOf(cm)), gi = ayn ? -1 : Math.max(0, Arrays.asList("auto", "cool", "max").indexOf(gm));
            String ch = emu ? "Emulator: Auto also listens for crackling sound (slowdowns the FPS counter hides)" : live && doms.size() > 3 ? "Now up to " + doms.get(2).mhz() + " MHz" + (sysHot ? " \u00b7 cooling" : "") : "Saved for this game";
            choiceRow(c, L, R, 514 * s, "CPU", ch, sysHot ? ORANGE : OK, new String[]{"Auto", "Cool", "Max", "AYN"},
                new String[]{"Lowest that stay smooth", "Capped at 65%", "Full speed, hotter", "Odin's own clocks"}, one(4, ci), 240);
            String gh = ayn ? "AYN mode runs the GPU too" : live && doms.size() > 3 ? "Now up to " + doms.get(3).mhz() + " MHz" : "Saved for this game";
            choiceRow(c, L, R, 628 * s, "GPU", gh, ayn ? DIM : OK, new String[]{"Auto", "Cool", "Max"},
                new String[]{"Lowest that stay smooth", "Capped at 65%", "Full speed, hotter"}, one(3, gi), 244);
            float m = (L + R) / 2;
            // Frame generation (lsfg-vk / ZeroFG via the Zygisk loader, tools/thorfg): read when the game starts
            int fi = Math.max(0, Arrays.asList(FGV).indexOf(user.getProperty(pkg + ".fg", "off"))), qi = Math.max(0, Arrays.asList(FGQ).indexOf(user.getProperty(pkg + ".fgq", "max")));
            int ei = Math.max(0, Arrays.asList("auto", "lsfg", "zerofg").indexOf(user.getProperty(pkg + ".fge", "auto")));
            String why = fgWhy(pkg), eng = fgEngine(pkg); boolean zf = "zerofg".equals(eng), dll = fgDll() != null, crashed = zf && zfgFailed(pkg);
            if (why == null && crashed) why = "ZeroFG crashed this game: pick Lossless, or tap ZeroFG to retry";
            if (why == null && !zf && !dll) why = "No Lossless.dll: pick it in the Thor Tuner app > Performance";
            String fgh = why != null ? why : pend ? "Changed: tap Restart below to apply" : fi == 0 ? "More frames from the GPU, applies on start" : (zf ? "ZeroFG" : "Lossless") + ", always 120 Hz";
            boolean off = why != null && (why.startsWith("Needs") || why.startsWith("Restart") || why.startsWith("This game"));
            String[] fs2 = new String[4]; // what each choice will make: game fps x n, up to 120 (the screen)
            fs2[0] = gb > 0 ? gb + " fps" : "Native"; for (int o = 1; o < 4; o++) fs2[o] = gb > 0 ? Math.min(120, gb * (o + 1)) + " fps" + (gb * (o + 1) > 123 ? " max" : "") : new String[]{"", "Double", "Triple", "Quadruple"}[o];
            rowDim = off; choiceRow(c, L, R, 286 * s, "Frame generation", fgh, why != null || pend ? ORANGE : OK, new String[]{"Off", "2x", "3x", "4x"}, fs2, one(4, fi), 120);
            if (off && fi > 0) reg(L, 322 * s, L + (R - L) / 4, 386 * s, 120); // greyed but still on: Off stays tappable
            if (why != null && why.startsWith("Needs")) { // one tap turns Zygisk on (Magisk setting), then a restart
                String pl = "Turn on Zygisk"; float pw = tw(pl, 19, R7) + 36 * s, pr = R - 6 * s, pl0 = pr - pw, pt = 286 * s - 4 * s, pb = 286 * s + 34 * s;
                rr(c, pl0, pt, pr, pb, 19, pressed == 119 ? 0xFFBDBDBD : ACC, 0); tx(c, pl, pl0 + 18 * s, pb - 12 * s, 19, INK, R7); reg(pl0, pt - 6 * s, pr, pb + 6 * s, 119); }
            float mid2 = (L + R) / 2; boolean qd = off || fi == 0;
            boolean qz = qd || zf; // ZeroFG has one setting on the Thor (ReallyZero): Quality is for Lossless
            rowDim = qz; choiceRow(c, L, mid2 - 8 * s, 400 * s, "Quality", zf && !qd ? "Lossless only" : null, DIM, new String[]{"Max", "Balanced", "Eco"},
                new String[]{"Full motion", "75% motion", "Least GPU"}, one(3, qi), 124);
            rowDim = qd; choiceRow(c, mid2 + 8 * s, R, 400 * s, "Engine", null, OK, new String[]{"Auto", "Lossless", "ZeroFG"},
                new String[]{dll ? "Lossless" : "ZeroFG now", dll ? "Your DLL" : "Needs DLL", crashed ? "Crashed here" : "Free"}, one(3, ei), 127);
        }

        float tdpShown = 6;
        // Picture: brightness and saturation sliders, then Adaptive HDR
        // Picture: everything about how the screen looks: brightness, saturation, Adaptive HDR, screen filter
        static final float CH = 166; // Display page card height (name, caption + value, slider)
        static String pct(int v) { return v < 0 ? "-" : Math.round(Math.min(1, v / 255f) * 100) + "%"; }
        void picturePage(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            boolean jn = "1".equals(bset("brij")), au = briAuto();
            String per = (sPkg != null ? "Saved for this game" : "No game open: these are the settings outside games") + (jn ? " \u00b7 one slider moves both screens" : "") + (au ? " \u00b7 Auto: screens dim as the Thor heats up" : "");
            tx(c, fit(per, 19, R4, R - L), L + 4 * s, 208 * s, 19, sPkg != null ? OK : DIM, R4);
            float w3 = (R - L - 24 * s) / 3, a2 = L + w3 + 12 * s, a3 = a2 + w3 + 12 * s;
            // Join (v5.5, user): the two brightness cards visibly become one. The Top card stretches over the Bottom card, which slides
            // under it and fades; joined = one "Both screens" slider with Join + Auto on it. Unjoining plays it backwards.
            float j = Math.max(0, Math.min(1, spring(30500, jn ? 1000 : 0) / 1000f)); // clamped: the spring's overshoot must not push into the Colour card
            if (j < 0.995f) { int h0 = hn; c.saveLayerAlpha(a2 - 70 * s, 210 * s, a2 + w3 + 10 * s, 400 * s, Math.round(255 * (1 - j))); c.translate(-j * 70 * s, 0);
                cap = "Brightness"; slCard(c, a2, a2 + w3, 222 * s, 138, "Bottom screen", "", botShown, 255, pct(botShown), false, 139, "Auto", au, CH);
                c.restore(); if (j > 0.5f) hn = h0; } // half joined: its taps go to the merged card
            if (j > 0.5f) { pill2 = "Auto"; pill2Id = 139; pill2On = au; }
            lab2 = "Both screens"; lab2K = j;
            cap = j > 0.5f ? "Brightness, top and bottom together" : "Brightness"; slCard(c, L, L + w3 + j * (w3 + 12 * s), 222 * s, 130, "Top screen", "", briShown, 255, pct(briShown), false, 137, "Join", jn, CH);
            cap = "Saturation, top screen"; slCard(c, a3, R, 222 * s, 132, "Colour", "", satShown, 200, satShown < 0 ? "-" : satShown + "%", false, 0, null, false, CH);
            if (!game) { String t = "Open a game to set its Adaptive HDR and screen filter"; tx(c, t, (L + R) / 2 - tw(t, 24, R6) / 2, 600 * s, 24, MUTE, R6); return; }
            String hv = hdrOf(pkg); int hs = Math.max(0, Arrays.asList(HDRU).indexOf(hv));
            String hh = hs == 0 ? "Off: the game's own picture. Auto: reads every scene, brightness managed for you (no GPU cost)" : !pkg.equals(sPkg) ? (hs == 1 ? "Auto: reads every scene and manages brightness by itself" : "Saved for this game") : hdrT <= 0 ? (temp >= tempLimit() - 8 || heatDim < 1 ? "Paused while the Thor is hot" : "Starting")
                : String.format("%s: %s, brightness %d%%, colour +%d%%", hs == 1 ? "Auto" : "On", hdrHl > 0.3 ? "highlights x" + String.format("%.2f", Math.max(1, hdrR)) : hdrApl > 0.6 ? "bright scene, dimmed" : hdrApl < 0.3 ? "dark scene, deeper" : "mixed scene", (int) Math.round(hdrEff * 100), (int) Math.round(hdrS * 100));
            choiceRow(c, L, R, 410 * s, "Adaptive HDR", hh, OK, HDRUL, null, one(5, hs), 160);
            String v = fltOf(pkg); int sel = Math.max(0, Arrays.asList(FN).indexOf(v));
            rowHead(c, L, R, 554 * s, "Screen filter", pkg.equals(sPkg) ? "Saved for this game, applied live" : "Saved for this game", OK);
            float tw0 = (R - L - 9 * 8 * s) / 10, th = 112 * s;
            for (int o = 0; o < FN.length; o++) {
                float l = L + o % 10 * (tw0 + 8 * s), t = (568 + o / 10 * 120) * s, r = l + tw0, b = t + th; boolean on = o == sel, down = pressed == 200 + o;
                tileBg(c, l, t, r, b, 200 + o, on);
                preview(c, FN[o], l + 8 * s, t + 8 * s, r - 8 * s, t + 64 * s);
                String nm = fit(FL[o], 17, R7, tw0 - 10 * s); tx(c, nm, (l + r) / 2 - tw(nm, 17, R7) / 2, b - 16 * s, 17, on ? WHITE : 0xFFCFCFCF, R7);
                c.restore(); reg(l, t, r, b, 200 + o);
            }
            tx(c, fit(FL[sel] + ": " + fd(FN[sel]) + (fltHasPattern(FN[sel]) ? ". Pattern overlay: composited by the display, no FPS cost" : sel > 0 ? ". Colour only: free" : ""), 20, R4, R - L - 8 * s), L + 4 * s, 834 * s, 20, DIM, R4);
        }
        // LIGHTS (user 2026-12-12): per-game stick lights. Default = the Thor Tuner app's setting; Auto = screen colours (dims as the Thor
        // heats up); a colour; Off. Brightness per game too. gov_user <pkg>.led = auto|off|rrggbb, <pkg>.ledbri = 0-100.
        static final int[] LC = {0xFF2020, 0xFF7A00, 0xFFD000, 0x20E040, 0x00D8FF, 0x2050FF, 0x9040FF, 0xFF40B0, 0xFFFFFF, 0xFFB070};
        static final String[] LCN = {"Red", "Orange", "Yellow", "Green", "Cyan", "Blue", "Purple", "Pink", "White", "Warm"};
        void lightsPage(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            if (!game) { String t = "Open a game to set its stick lights (the app sets them outside games)"; tx(c, t, (L + R) / 2 - tw(t, 24, R6) / 2, 500 * s, 24, MUTE, R6); return; }
            String v = user.getProperty(pkg + ".led"); int mi = v == null ? 0 : "auto".equals(v) ? 1 : "dark".equals(v) ? 3 : 2;
            String sh = pkg.equals(sPkg) ? ledShown() : null;
            choiceRow(c, L, R, 190 * s, "Stick lights", sh == null ? "Saved for this game" : "off".equals(sh) ? "Now: off" : "system".equals(sh) ? "Now: AYN's colour" : "Now: #" + sh.replace(",", " #"), OK,
                new String[]{"Default", "Auto", "Colour", "Off"}, new String[]{"App's setting", "Screen colours", "Pick below", "Lights off"}, one(4, mi), 284);
            rowHead(c, L, R, 340 * s, "Colour", mi == 2 ? "Saved for this game" : "Tap one to use it in this game", OK);
            float tw0 = (R - L - 9 * 8 * s) / 10, th = 112 * s; int sel = -1;
            if (mi == 2) try { int cv = Integer.parseInt(v, 16); for (int o = 0; o < LC.length; o++) if (LC[o] == cv) sel = o; } catch (Exception e) { }
            for (int o = 0; o < LC.length; o++) {
                float l = L + o * (tw0 + 8 * s), t = 356 * s, r = l + tw0, b = t + th; boolean down = pressed == 290 + o;
                tileBg(c, l, t, r, b, 290 + o, o == sel);
                p.setColor(alpha(0xFF000000 | LC[o], 0.25f)); c.drawCircle((l + r) / 2, t + 44 * s, 34 * s, p); // soft glow of the colour
                p.setColor(0xFF000000 | LC[o]); c.drawCircle((l + r) / 2, t + 44 * s, 25 * s, p);
                String nm = fit(LCN[o], 17, R7, tw0 - 10 * s); tx(c, nm, (l + r) / 2 - tw(nm, 17, R7) / 2, b - 16 * s, 17, o == sel ? WHITE : 0xFFCFCFCF, R7);
                c.restore(); reg(l, t, r, b, 290 + o);
            }
            long lb = num(user.getProperty(pkg + ".ledbri"), -1); int lv = drag == 288 ? ledShown2 : lb >= 0 ? (int) lb : -1;
            slCard(c, L, R, 500 * s, 288, "Brightness", lb >= 0 ? "Saved for this game" : "Default: the app's stick brightness", lv < 0 ? ledPct() : lv, 100, lv < 0 ? "Default" : lv + "%", lv < 0, 283, "Default", lb < 0);
            String[] ex = {"Auto follows the colours on the top screen and gets dimmer as the Thor heats up.", "Standby still turns the lights off; low battery and heat warnings still show over any choice."};
            for (int i = 0; i < ex.length; i++) tx(c, fit(ex[i], 20, R4, R - L - 8 * s), L + 4 * s, (720 + i * 32) * s, 20, DIM, R4);
        }
        // a strip of colours run through the filter's matrix, with its pattern drawn at 2x so it reads at tile size
        static final int[] PV = {0xFFFF3B30, 0xFFFF9500, 0xFFFFCC00, 0xFF34C759, 0xFF32ADE6, 0xFF007AFF, 0xFFAF52DE, 0xFF000000, 0xFF555555, 0xFFAAAAAA, 0xFFFFFFFF};
        void preview(android.graphics.Canvas c, String f, float l, float t, float r, float b) {
            float[] mx = fltMat(f); float bw = (r - l) / PV.length;
            c.save(); path.reset(); path.addRoundRect(l, t, r, b, 12 * s, 12 * s, android.graphics.Path.Direction.CW); c.clipPath(path);
            for (int i = 0; i < PV.length; i++) { int col = PV[i];
                if (mx != null) { float[] in = {(col >> 16 & 255) / 255f, (col >> 8 & 255) / 255f, (col & 255) / 255f}; int o = 0xFF000000;
                    for (int k = 0; k < 3; k++) { float x = mx[k * 4] * in[0] + mx[k * 4 + 1] * in[1] + mx[k * 4 + 2] * in[2] + mx[k * 4 + 3]; o |= Math.round(Math.max(0, Math.min(1, x)) * 255) << (16 - 8 * k); } col = o; }
                p.setColor(col); c.drawRect(l + i * bw, t, l + (i + 1) * bw + 1, b, p); }
            int sc = 2; // pattern rows / columns, same alphas as the real overlay
            for (int y = 0; t + y * sc < b; y++) { int a = fltPx(f, 1, y, 9999, 9999); if (a > 0) { p.setColor(a << 24); c.drawRect(l, t + y * sc * s * 1.5f, r, t + (y + 1) * sc * s * 1.5f, p); } }
            for (int x = 0; l + x * sc < r; x++) { int a = fltPx(f, x, 0, 9999, 9999); if (a > 0 && fltPx(f, x, 1, 9999, 9999) > 0) { p.setColor(a << 24); c.drawRect(l + x * sc * s * 1.5f, t, l + (x + 1) * sc * s * 1.5f, b, p); } }
            if (fltPx(f, 0, 0, 9999, 9999) > fltPx(f, 4992, 4992, 9999, 9999)) { long k = 1L << 60 | (long) l << 40 | (long) t << 20 | (long) (r - l); android.graphics.Shader v = cardSh.get(k);
                if (v == null) cardSh.put(k, v = new android.graphics.RadialGradient((l + r) / 2, (t + b) / 2, (r - l) * .75f, new int[]{0, 0, 0xA0000000}, new float[]{0, .55f, 1}, android.graphics.Shader.TileMode.CLAMP));
                p.setColor(0xFF000000); p.setShader(v); c.drawRect(l, t, r, b, p); p.setShader(null); }
            c.restore();
        }
        void soundPage(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            tx(c, fit(sPkg != null ? "Saved for this game" : "No game open: volume is the system setting", 19, R4, R - L), L + 4 * s, 208 * s, 19, sPkg != null ? OK : DIM, R4);
            slCard(c, L, R, 222 * s, 131, "Volume", "Media", volShown, volMaxV, volShown < 0 || volMaxV <= 0 ? "-" : Math.round(Math.min(1, volShown / (float) volMaxV) * 100) + "%", false);
            if (!game) { String t = "Open a game to set its speaker sound"; tx(c, t, (L + R) / 2 - tw(t, 24, R6) / 2, 560 * s, 24, MUTE, R6); return; }
            String a = gget(pkg, "audio", "std");
            choiceRow(c, L, R, 440 * s, "Speaker sound", "Speakers only, headphones are left alone", DIM, new String[]{"Standard", "Bass", "Voice", "Night"},
                new String[]{"Tuned speaker EQ", "More low end", "Clearer speech", "Loud parts tamed"}, one(4, Math.max(0, Arrays.asList("std", "bass", "voice", "night").indexOf(a))), 192);
            rowNote(c, L, R, 440 * s, "Changes only the built-in speakers' sound. Recommended: Standard");
        }
        void powerPage(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            tx(c, fit(sPkg != null ? "Saved for this game" : "No game open: the fan setting is used outside games", 19, R4, R - L), L + 4 * s, 208 * s, 19, sPkg != null ? OK : DIM, R4);
            int man = fanMan(), live = fanPctOf(fanWritten < 0 ? 0 : fanWritten), fv = drag == 133 ? fanShown : man >= 0 ? man : live;
            slCard(c, L, R, 222 * s, 133, "Fan", man < 0 ? "Cools as needed" : "Fixed speed, full near the heat limit", fv, 100, (man < 0 ? "Auto \u00b7 " : "") + fv + "%", man < 0, 134, "Automatic", man < 0);
            if (!game) { String t = "Open a game to set its power limit"; tx(c, t, (L + R) / 2 - tw(t, 24, R6) / 2, 560 * s, 24, MUTE, R6); return; }
            double tw = tdpOf(pkg), now0 = pwrEma; boolean off = tw <= 0, live2 = pkg.equals(sPkg);
            String val = drag == 135 ? String.format("%.1f W", tdpShown) : off ? "Off" : String.format("%.1f W", tw);
            String note = off ? "Drag to set a limit" : pwrZero >= 120 ? "No power reading: limit can't act" : live2 && now0 > 0 ? String.format("Now %.1f W", now0) : "On battery";
            float fv2 = drag == 135 ? tdpShown : off ? 0 : (float) tw;
            slCard(c, L, R, 430 * s, 135, "Power limit", note, Math.round(fv2 * 10), 150, val, off, 136, off ? null : "Turn off", false);
            String[] ex = off ? new String[]{"Off: Thor Tuner picks the clocks as usual.", "A limit (3-15 W) keeps the whole Thor under that draw: the governor still picks the", "lowest clocks that hold your fps, and only steps the hungriest part down when over it."}
                : new String[]{"The governor picks clocks as usual, under a ceiling that keeps the Thor near " + String.format("%.1f W.", tw), "Over it, the hungriest part steps down; with room, clocks come back. Heat protection still", "comes first. Measured on battery; while charging it holds."};
            float m = (L + R) / 2; // Cores and Memory live here since v5.2 (Performance has Frame generation)
            choiceRow(c, L, m - 8 * s, 628 * s, "Cores", "", OK, new String[]{"Auto", "All on"}, new String[]{"Spare cores rest", "Never parked"},
                one(2, "0".equals(user.getProperty(pkg + ".park")) ? 1 : 0), 247);
            choiceRow(c, m + 8 * s, R, 628 * s, "Memory", "", OK, new String[]{"Auto", "Off"}, new String[]{"Game first", "Apps run freely"},
                one(2, "0".equals(user.getProperty(pkg + ".mem")) ? 1 : 0), 249);
            for (int i = 0; i < ex.length; i++) tx(c, fit(ex[i], 20, R4, R - L - 8 * s), L + 4 * s, (776 + i * 32) * s, 20, DIM, R4);
        }
        void capturePage(android.graphics.Canvas c, float L, float R, boolean game) {
            boolean rp = "on".equals(user.getProperty("replay", "off"));
            choiceRow(c, L, R, 190 * s, "Instant replay", rp ? (sPkg != null ? "Recording this game (720p, no sound)" : "Records while a game runs") : "Off: nothing is recorded", rp ? OK : DIM, new String[]{"Off", "On"},
                new String[]{"Nothing recorded", "Keeps the last 20-40 s"}, one(2, rp ? 1 : 0), 190);
            boolean both = shotBoth();
            choiceRow(c, L, R, 330 * s, "Screenshot takes", "Thor Manager hides for the shot, then comes back", DIM, new String[]{"Both screens", "Top screen"},
                new String[]{"Top above bottom, one picture", "The game only"}, one(2, both ? 0 : 1), 310);
            float m = (L + R) / 2, t = 476 * s, b = 612 * s;
            for (int i = 0; i < 2; i++) {
                float l = i == 0 ? L : m + 6 * s, r = i == 0 ? m - 6 * s : R; int id = 5 + i; boolean en = i == 0 || rp && sPkg != null, down = pressed == id;
                pushPress(c, id, l, t, r, b); if (en) raised(c, l, t, r, b, 22, down); else rr(c, l, t, r, b, 22, 0xFF0E0E0E, 0);
                String a = i == 0 ? "Screenshot" : "Save clip", sb = i == 0 ? (both ? "Both screens" : "Top screen") : !rp ? "Turn on instant replay first" : sPkg == null ? "Only while a game runs" : "The last 20-40 s";
                tx(c, a, (l + r) / 2 - tw(a, 30, R7) / 2, t + 62 * s, 30, en ? WHITE : MUTE, R7); tx(c, sb, (l + r) / 2 - tw(sb, 19, R4) / 2, t + 100 * s, 19, DIM, R4);
                c.restore(); if (en) reg(l, t, r, b, id);
            }
            String[] info = {"Screenshots go to Pictures/Screenshots/<game name>, clips to Movies (both show in the gallery).", "Instant replay uses the hardware video encoder, so it costs little. Android 13 can't record game sound.",
                "Pause, Screenshot and Save clip are also on the monitor page."};
            for (int i = 0; i < info.length; i++) tx(c, fit(info[i], 20, R4, R - L - 8 * s), L + 4 * s, (662 + i * 34) * s, 20, DIM, R4);
            String ls = lastSaved; if (ls != null) tx(c, fit("Last saved: " + ls, 22, R6, R - L - 8 * s), L + 4 * s, 800 * s, 22, OK, R6);
        }
        // GALLERY (v5.0, user 2026-12-11): only this game's screenshots and clips, newest first. A shot opens right here (Prev / Next);
        // a clip opens in the video player on this screen. Everything (all games, share) is in the Thor Tuner app's Gallery.
        // the part of a picture that fills a w x h tile without stretching, from the top (a both-screens shot shows its top screen)
        static android.graphics.Rect cropTop(android.graphics.Bitmap bm, float w, float h) {
            int bw = bm.getWidth(), bh = bm.getHeight(); if (bw * h > bh * w) { int cw = Math.round(bh * w / h); return new android.graphics.Rect((bw - cw) / 2, 0, (bw + cw) / 2, bh); }
            return new android.graphics.Rect(0, 0, bw, Math.max(1, Math.round(bw * h / w))); }
        void galleryPage(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            if (!game) { String t = "Open a game to see its screenshots and clips"; tx(c, t, (L + R) / 2 - tw(t, 26, R6) / 2, 520 * s, 26, MUTE, R6); return; }
            long now = System.currentTimeMillis();
            if (!pkg.equals(galFor) || now - galAt > 8000) { galFor = pkg; galAt = now; new Thread(() -> galScan(pkg)).start(); }
            List<String> g = galFiles; String v = galView;
            if (v != null) { // viewer
                android.graphics.Bitmap b = galBig; float t = 196 * s, bt = 770 * s;
                rr(c, L, t, R, bt, 18, WELL, 0);
                if (b != null && v.equals(galBigFor)) { float sc = Math.min((R - L - 16 * s) / b.getWidth(), (bt - t - 16 * s) / b.getHeight()), w = b.getWidth() * sc, h = b.getHeight() * sc, l = (L + R - w) / 2, tp = (t + bt - h) / 2;
                    c.save(); path.reset(); path.addRoundRect(l, tp, l + w, tp + h, 12 * s, 12 * s, android.graphics.Path.Direction.CW); c.clipPath(path); c.drawBitmap(b, null, new android.graphics.RectF(l, tp, l + w, tp + h), p); c.restore(); }
                else { String m = "Loading"; tx(c, m, (L + R) / 2 - tw(m, 24, R6) / 2, (t + bt) / 2, 24, MUTE, R6); }
                int i = g.indexOf(v); String nm = new File(v).getName().replace("ThorTuner_", "").replace(".png", "");
                tx(c, fit((i + 1) + " of " + g.size() + "  \u00b7  " + nm, 19, R4, R - L), L + 4 * s, 806 * s, 19, DIM, R4);
                float bw = (R - L - 24 * s) / 3, y0 = 820 * s, y1 = 866 * s;
                String[] lb = {"\u2039 Previous", "Back to gallery", "Next \u203a"};
                for (int k = 0; k < 3; k++) { float l = L + k * (bw + 12 * s); boolean dn = pressed == 268 + k; rr(c, l, y0, l + bw, y1, 14, dn ? TONAL_DOWN : TONAL, 0); tx(c, lb[k], l + bw / 2 - tw(lb[k], 20, R7) / 2, (y0 + y1) / 2 + 7 * s, 20, WHITE, R7); reg(l, y0, l + bw, y1, 268 + k); }
                return;
            }
            int shots = 0, clips = 0; for (String f : g) if (f.endsWith(".mp4")) clips++; else shots++;
            rowHead(c, L, R, 216 * s, gameTitle(pkg), shots + " screenshot" + (shots == 1 ? "" : "s") + " \u00b7 " + clips + " clip" + (clips == 1 ? "" : "s"), DIM);
            if (g.isEmpty()) { String[] t = {"Nothing captured in this game yet.", "Screenshot and Save clip are on the monitor page and in Capture."};
                for (int k = 0; k < 2; k++) tx(c, t[k], (L + R) / 2 - tw(t[k], 24, R4) / 2, (480 + k * 44) * s, 24, MUTE, R4); return; }
            float gw = (R - L - 3 * 14 * s) / 4, gh = gw * 9 / 16;
            for (int k = 0; k < Math.min(8, g.size()); k++) {
                String f = g.get(k); float l = L + k % 4 * (gw + 14 * s), t = 240 * s + k / 4 * (gh + 60 * s), r = l + gw, b = t + gh; boolean dn = pressed == 260 + k;
                rr(c, l, t, r, b, 14, S1, 0);
                android.graphics.Bitmap th = galThumbs.get(f);
                if (th != null) { c.save(); path.reset(); path.addRoundRect(l, t, r, b, 14 * s, 14 * s, android.graphics.Path.Direction.CW); c.clipPath(path); c.drawBitmap(th, cropTop(th, r - l, b - t), new android.graphics.RectF(l, t, r, b), p); c.restore(); }
                if (dn) { p.setColor(0x55FFFFFF); c.drawRoundRect(l, t, r, b, 14 * s, 14 * s, p); }
                if (f.endsWith(".mp4")) { float cx = (l + r) / 2, cy = (t + b) / 2; p.setColor(0x99000000); c.drawCircle(cx, cy, 30 * s, p); p.setColor(WHITE); path.reset(); path.moveTo(cx - 9 * s, cy - 14 * s); path.lineTo(cx + 15 * s, cy); path.lineTo(cx - 9 * s, cy + 14 * s); path.close(); c.drawPath(path, p); }
                String when = new java.text.SimpleDateFormat("d MMM, HH:mm").format(new Date(new File(f).lastModified()));
                tx(c, (f.endsWith(".mp4") ? "Clip \u00b7 " : "") + when, l + 4 * s, b + 30 * s, 18, DIM, R4);
                reg(l, t, r, b, 260 + k);
            }
            String tf = galTopFor; if (galTopV != null && tf != null && g.contains(tf)) { // v5.6: a picture is up on the top screen: what to do with it
                float bw = (R - L - 36 * s) / 4, y0 = 812 * s, y1 = 862 * s; boolean arm = System.currentTimeMillis() - galDelArm < 3000;
                String[] lb = {"Share", "Open in Gallery", "Set as\u2026", arm ? "Tap again to delete" : "Delete"};
                for (int k = 0; k < 4; k++) { float l = L + k * (bw + 12 * s); boolean dn = pressed == 272 + k, red = k == 3 && arm;
                    rr(c, l, y0, l + bw, y1, 14, red ? 0xFF3A1512 : dn ? TONAL_DOWN : TONAL, 0); String t = fit(lb[k], 19, R7, bw - 12 * s);
                    tx(c, t, l + bw / 2 - tw(t, 19, R7) / 2, (y0 + y1) / 2 + 7 * s, 19, red ? HOT : WHITE, R7); reg(l, y0, l + bw, y1, 272 + k); }
                if (arm) kick(); }
            else if (g.size() > 8) { String m = "+" + (g.size() - 8) + " more in the Thor Tuner app's Gallery"; tx(c, m, L + 4 * s, 806 * s, 19, MUTE, R4); }
        }
        int fanShown = -1;
        static final String[] PADV = {"auto", "xbox", "nintendo"}, GYV = {"off", "low", "med", "high"}, XHV = {"off", "dot", "cross", "circle"};
        void controlsPage(android.graphics.Canvas c, float L, float R, String pkg) {
            String pv = gget(pkg, "pad", "auto");
            choiceRow(c, L, R, 190 * s, "Button layout", padShown >= 0 && pkg.equals(sPkg) ? "Now: " + padName(padShown) : "Saved for this game", OK, new String[]{"Auto", "Xbox / PS5", "Nintendo"},
                new String[]{"Nintendo for its emulators", "Bottom button confirms", "As printed"}, one(3, Math.max(0, Arrays.asList(PADV).indexOf(pv))), 170);
            rowNote(c, L, R, 190 * s, "Which face button confirms. Auto uses Nintendo layout in Nintendo emulators. Recommended: Auto");
            String tb = gget(pkg, "turbo", ""); boolean[] ton = new boolean[6]; for (int i = 0; i < 6; i++) ton[i] = ("," + tb + ",").contains("," + TB_N[i] + ",");
            choiceRow(c, L, R, 358 * s, "Turbo", tb.isEmpty() ? "Hold a picked button to repeat it" : "Hold to repeat, about 12 presses a second", DIM, TB_N, null, ton, 173);
            rowNote(c, L, R, 358 * s, "Only for games that need button mashing. Recommended: none");
            String g = gget(pkg, "gyro", "off"); boolean l2 = "1".equals(gget(pkg, "gyrol2", "0")); float gy = 526 * s;
            choiceRow(c, L, R, gy, "Gyro aim", "", OK, new String[]{"Off", "Low", "Medium", "High"}, new String[]{"", "Tilt to aim", "Tilt to aim", "Tilt to aim"}, one(4, Math.max(0, Arrays.asList(GYV).indexOf(g))), 180);
            rowNote(c, L, R, gy, "Tilting the Thor moves the right stick. Keeps the motion sensor on (a little battery). Recommended: Off");
            { toggle(c, R, gy - 14 * s, gy + 28 * s, "Only while L2 is held", l2, 184); // filled toggle in the row header, same as the other pills
              tx(c, "Experimental", L + 4 * s + tw("Gyro aim   ", 26, R7), gy + 24 * s, 18, MUTE, R4); }
            String x = gget(pkg, "xhair", "off");
            choiceRow(c, L, R, 694 * s, "Crosshair", "Centre of the top screen", DIM, new String[]{"Off", "Dot", "Cross", "Circle"}, null, one(4, Math.max(0, Arrays.asList(XHV).indexOf(x))), 186);
        }
        // a full-width slider card that drags anywhere (relative); auto = knob drawn hollow (showing the live value, not a setting)
        void slCard(android.graphics.Canvas c, float L, float R, float y, int id, String lab, String note, int v, int mx, String val, boolean auto) { slCard(c, L, R, y, id, lab, note, v, mx, val, auto, 0, null, false, 184); }
        void slCard(android.graphics.Canvas c, float L, float R, float y, int id, String lab, String note, int v, int mx, String val, boolean auto, int pillId, String pill, boolean pillOn) { slCard(c, L, R, y, id, lab, note, v, mx, val, auto, pillId, pill, pillOn, 184); }
        // a full-width slider card that drags anywhere (relative); auto = knob drawn grey (a live value, not a setting).
        // pill: an optional toggle at the top right (Automatic / Off), registered before the card so it wins the tap
        // optional extras for the next slCard (consumed): a second pill left of the first, and a label that crossfades to lab2 by lab2K
        int pill2Id; String pill2; boolean pill2On; String lab2; float lab2K; String cap; // cap: what the slider sets, on a second line with the value (Display page)
        void slCard(android.graphics.Canvas c, float L, float R, float y, int id, String lab, String note, int v, int mx, String val, boolean auto, int pillId, String pill, boolean pillOn, float hh) {
            String p2 = pill2, l2 = lab2, cp = cap; float l2k = lab2K; pill2 = null; lab2 = null; lab2K = 0; cap = null;
            float x = L + 30 * s, w = R - L - 60 * s, ty0 = y + (hh - 46) * s; slW = w;
            float f = v < 0 || mx <= 0 ? 0 : Math.min(1, v / (float) mx), ka = spring(60000 + id, drag == id ? 1000 : 0) / 1000f;
            panel(c, L, y, R, y + hh * s, 26); if (ka > 0.01f) rr(c, L, y, R, y + hh * s, 26, alpha(WHITE, 0.05f * ka), 0); // the card lifts a shade while dragged
            float pr = R - 26 * s, pt = y + 20 * s, pb = y + 68 * s;
            if (pill != null) pr = toggle(c, pr, pt, pb, pill, pillOn, pillId) - 12 * s;
            if (p2 != null) pr = toggle(c, pr, pt, pb, p2, pill2On, pill2Id) - 12 * s;
            float lx = L + 30 * s, vw = 0;
            if (cp != null) { float cw = tx(c, cp + "  ", lx, y + 92 * s, 20, DIM, R4); tx(c, val, lx + cw, y + 92 * s, 20, WHITE, R7); } else vw = txR(c, val, pr, y + 54 * s, 28, WHITE, R7);
            if (l2 != null && l2k > 0.001f) { tx(c, lab, lx, y + 54 * s, 28, alpha(WHITE, 1 - Math.min(1, l2k * 2)), R7); tx(c, l2, lx, y + 54 * s, 28, alpha(WHITE, Math.max(0, l2k * 2 - 1)), R7); /* out, then in: never two labels on top of each other */ lab = l2k > 0.5f ? l2 : lab; }
            else tx(c, lab, lx, y + 54 * s, 28, WHITE, R7);
            if (note != null && !note.isEmpty()) { float nx = lx + tw(lab + "  ", 28, R7); tx(c, fit(note, 18, R4, pr - vw - 24 * s - nx), nx, y + 54 * s, 18, DIM, R4); }
            slider(c, id, x, w, ty0, f, auto);
            reg(L, y, R, y + hh * s, id); // the whole card drags
        }
        // green up to limit-20 (60), fading to orange at limit-10 (70), to red at limit-2 (78: clocks trimmed, 80 = ceiling)
        int heat(long t) { int lim = tempLimit(); return grad(t, lim - 20, lim - 10, lim - 2); }
        static int grad(double t, double g, double o, double rd) {
            if (t <= g) return OK; if (t >= rd) return HOT;
            int a = t < o ? OK : ORANGE, b = t < o ? ORANGE : HOT; double f = t < o ? (t - g) / (o - g) : (t - o) / (rd - o);
            int rr = (int) Math.round(((a >> 16) & 255) + f * (((b >> 16) & 255) - ((a >> 16) & 255))), gg = (int) Math.round(((a >> 8) & 255) + f * (((b >> 8) & 255) - ((a >> 8) & 255))), bb = (int) Math.round((a & 255) + f * ((b & 255) - (a & 255)));
            return 0xFF000000 | rr << 16 | gg << 8 | bb;
        }
        void warn(android.graphics.Canvas c, float cx, float cy, float sz) { // red warning triangle with a black "!"
            path.reset(); path.moveTo(cx, cy - sz * 0.62f); path.lineTo(cx + sz * 0.62f, cy + sz * 0.46f); path.lineTo(cx - sz * 0.62f, cy + sz * 0.46f); path.close();
            p.setColor(HOT); c.drawPath(path, p); float w = tw("!", sz * 0.62f / s, R7); tx(c, "!", cx - w / 2, cy + sz * 0.38f, sz * 0.62f / s, 0xFF000000, R7);
        }
        final double[] fv = new double[128], fs2 = new double[128], lv = new double[128];
        static String hzWord() { return "cap".equals(hzMode) ? " (FPS cap)" : "set".equals(hzMode) ? " (your setting)" : "auto".equals(hzMode) ? " (auto)" : "app".equals(hzMode) ? " (set by the game)" : "forced".equals(hzMode) ? " (Thor Tuner list)" : sPkg != null ? " (system)" : ""; }
        static String padName(int m) { return m == 0 ? "PS5 buttons" : m == 1 ? "Nintendo buttons" : m == 2 ? "Buttons off" : ""; }
        float row(android.graphics.Canvas c, String k, String v, float l, float r, float y, int vc) { tx(c, k, l, y, 17, DIM, R4); return txR(c, v, r, y, 19, vc, MONOB); }
        // a horizontal meter: track, optional cap tick (green), fill
        void bar(android.graphics.Canvas c, float l, float r, float y, float fill, float cap, int col) {
            float h = 8 * s; p.setColor(S3); c.drawRoundRect(l, y, r, y + h, h / 2, h / 2, p);
            if (cap >= 0) { p.setColor(0xFF3C3C41); c.drawRoundRect(l, y, l + (r - l) * cap, y + h, h / 2, h / 2, p); }
            if (fill > 0.005f) { p.setColor(col); c.drawRoundRect(l, y, l + Math.max(h, (r - l) * Math.min(1, fill)), y + h, h / 2, h / 2, p); }
            if (cap >= 0) { p.setColor(OK); float cx = Math.min(r - 1.5f * s, l + (r - l) * cap); c.drawRect(cx - 1.5f * s, y - 4 * s, cx + 1.5f * s, y + h + 4 * s, p); } // the tick is always shown, also at the top clock
        }
        void titleR(android.graphics.Canvas c, float r, float t, String v, int col) { txR(c, v, r - 18 * s, t + 33 * s, 19, col, MONOB); }
        float kv(android.graphics.Canvas c, float x, float y, String k, String v, int col) { x += tx(c, k + " ", x, y, 21, DIM, R4); return x + tx(c, v, x, y, 23, col, MONOB) + 26 * s; }
        void monitor(android.graphics.Canvas c, float L, float R, long ms) {
            int lim = tempLimit(); long tt = Math.max(cpuT, gpuT); boolean hot = tt >= lim - 2, run = sPkg != null;
            // status line: state, refresh rate, button layout, what is making room for the game
            float x = L, y = 96 * s;
            if (hot) { warn(c, x + 14 * s, y - 9 * s, 28 * s); x += 36 * s; x += tx(c, "Too hot, " + (tt >= lim ? "clocks cut" : "cooling down"), x, y, 22, HOT, R6); }
            else if (on("gov") && boosting() && boostFor != null && boostFor.equals(vis[0])) { float dr = (5 + 2 * (float) wave(ms, 1.2)) * s; p.setColor(ORANGE); c.drawCircle(x + 7 * s, y - 8 * s, dr, p); x += 22 * s; // smart loading: the dot breathes until it has loaded
                x += tx(c, lbCut > 0 ? "Loading, clocks eased for heat" : "Loading, full clocks", x, y, 22, ORANGE, R6); }
            else if (run) { boolean chg = ms - changedAt < 8000; p.setColor(chg ? WHITE : OK); c.drawCircle(x + 7 * s, y - 8 * s, 7 * s, p); x += 22 * s; x += tx(c, chg ? "Changing clocks" : searching ? "Steady, learning" : "Steady", x, y, 22, chg ? WHITE : OK, R6); }
            StringBuilder sb = new StringBuilder();
            sb.append(curHz).append(" Hz").append(hzWord());
            String pn = padName(padShown); if (!pn.isEmpty()) sb.append("  \u00b7  ").append(pn);
            if (run && !demoted.isEmpty()) sb.append("  \u00b7  ").append(demoted.size()).append(demoted.size() == 1 ? " app held back" : " apps held back");
            if (heatDim < 1) sb.append("  \u00b7  screens + lights ").append(Math.round(heatDim * 100)).append("%");
            if (run && tdpOnNow) sb.append("  \u00b7  ").append(String.format("power limit %.1f W", tdpOf(sPkg)));
            if (run && sessCap > 0) sb.append("  \u00b7  ").append(sessCap).append(" fps cap");
            if (paused) sb.append("  \u00b7  paused");
            String pl = played(sPkg); if (run && !pl.isEmpty()) sb.append("  \u00b7  ").append(pl);
            tx(c, fit((x > L ? "  \u00b7  " : "") + sb, 22, R4, R - x), x, y, 22, DIM, R4);

            // three big tiles: FPS, TEMPERATURE (all in one), RAM
            float tT = 120 * s, tB = 340 * s, w3 = (R - L - 28 * s) / 3, a1 = L, a2 = L + w3 + 14 * s, a3 = a2 + w3 + 14 * s;
            long[] f = frames, la = lats; int k = f == null ? 0 : Math.min(f.length - 1, 127);
            double tgt = 1000.0 / Math.max(1, target), bad = tgt * 1.5, sum = 0, mx = 0; int hitch = 0, ln = 0;
            boolean have = run && k > 2;
            if (have) for (int i = 0; i < k; i++) { int j = f.length - k + i; double v = (f[j] - f[j - 1]) / 1e6; if (v > STILL_GAP / 1e6) v = tgt; /* nothing to draw (still picture), not a late frame */ fv[i] = v; fs2[i] = v; sum += v; mx = Math.max(mx, v); if (v > bad) hitch++; }
            if (have && la != null) for (int i = Math.max(0, la.length - k); i < la.length; i++) { double v = la[i] / 1e6; if (v > 0 && v < 500) lv[ln++] = v; }
            double p99 = 0, lat = 0;
            if (have) { Arrays.sort(fs2, 0, k); p99 = fs2[(int) Math.floor(0.99 * (k - 1))]; if (ln > 0) { Arrays.sort(lv, 0, ln); lat = lv[ln / 2]; } }
            float bx = 20 * s, by = tT + 124 * s, r1 = tT + 172 * s, r2 = tT + 206 * s;
            boolean slow = have && fps < target - 3 && !still(ms); card(c, a1, tT, a1 + w3, tB, "Frame rate"); if (have) pool(c, a1, tT, a1 + w3, tB, 24, slow ? HOT : OK, 0x24);
            if (have && elGen > 1 && sPkg.equals(elPkg)) txR(c, "game " + Math.round((double) fps / elGen) + " x" + elGen, a1 + w3 - 20 * s, tT + 35 * s, 17, DIM, R4);
            boolean stl = have && still(System.currentTimeMillis());
            if (stl) { tx(c, "still", a1 + bx, by, 80, OK, MONOB); tx(c, "picture not moving", a1 + bx, r1, 21, DIM, R4); }
            else if (have) {
                float w = big(c, String.valueOf(fps), a1 + bx, by, 80, fps >= target - 3 ? OK : HOT); tx(c, "/ " + target, a1 + bx + w + 12 * s, by, 28, DIM, R4);
                kv(c, a1 + bx, r1, "1% low", Math.round(Math.min(target, 1000 / p99)) + " fps", 1000 / p99 >= target * 0.9 ? WHITE : HOT);
                kv(c, a1 + bx, r2, "Latency", ln > 0 ? String.format("%.0f ms", lat) : "-", WHITE);
            } else { tx(c, "-", a1 + bx, by, 80, MUTE, MONOB); tx(c, run ? "waiting for frames" : "shows while a game runs", a1 + bx, r1, 21, MUTE, R4); }
            ring(c, -10, a1 + w3 - 62 * s, tT + 118 * s, 38 * s, stl ? 1 : have ? fps / (float) Math.max(1, target) : 0, stl || have && fps >= target - 3 ? ACC : HOT);
            card(c, a2, tT, a2 + w3, tB, "Temperature"); pool(c, a2, tT, a2 + w3, tB, 24, heat(tt / 3 * 3), 0x24);
            if (hot) warn(c, a2 + w3 - 34 * s, tT + 28 * s, 30 * s);
            { float w = big(c, String.valueOf(tt), a2 + bx, by, 80, heat(tt)); tx(c, "\u00b0C", a2 + bx + w + 6 * s, by, 28, DIM, R4);
              if (!hot) txR(c, "limit " + lim + "\u00b0C", a2 + w3 - 20 * s, tT + 35 * s, 18, MUTE, R4);
              ring(c, -12, a2 + w3 - 62 * s, tT + 118 * s, 38 * s, (tt - 30f) / Math.max(1, lim - 30), heat(tt)); // temperature from 30 C to the limit
              float xx = kv(c, a2 + bx, r1, "CPU", cpuT + "\u00b0", heat(cpuT)); kv(c, xx, r1, "GPU", gpuT + "\u00b0", heat(gpuT));
              long fr = rpm(); xx = kv(c, a2 + bx, r2, "Battery", btemp + "\u00b0", grad(btemp, 36, 41, 45)); kv(c, xx, r2, "Fan", fr < 0 ? "Odin" : fr == 0 ? "off" : (fr + 50) / 100 / 10.0 + "k", WHITE); }
            card(c, a3, tT, R, tB, "RAM used");
            { int rc = grad(ramUse, 50, 70, 88); String[] rp = ram.split("/"); String used = rp[0], tot = rp.length > 1 ? "/ " + rp[1] : "";
              float rs = Math.min(80, 80 * (R - 132 * s - a3 - bx - 12 * s - tw(tot, 28, R4)) / Math.max(1, tw(used, 80, MONOB))); // "10.4 / 16 GB" ran into the ring
              float w = big(c, used, a3 + bx, by, rs, rc); tx(c, tot, a3 + bx + w + 12 * s, by, 28, DIM, R4);
              txR(c, Math.round(ramUse) + "% used", R - 20 * s, tT + 35 * s, 18, rc, R6); ring(c, -11, R - 62 * s, tT + 118 * s, 38 * s, (float) ramUse / 100, rc);
              kv(c, a3 + bx, r1, "Game", run && gameRss > 0 ? String.format("%.1f GB", gameRss / 1048576.0) : "-", WHITE);
              kv(c, a3 + bx, r2, "Memory bus", ddr, WHITE); }

            // FRAME TIME graph, full width: dashed = the target, red = late frames
            float pt = 354 * s, pb = 494 * s; card(c, L, pt, R, pb, "Frame time");
            if (have) { float w = txR(c, stl ? "still picture" : hitch + " late", R - 20 * s, pt + 35 * s, 19, hitch > 0 && !stl ? HOT : OK, R6); // idle gaps of a still menu are not late frames
                txR(c, String.format("avg %.1f ms   worst %.1f ms   ", sum / k, mx), R - 20 * s - w, pt + 35 * s, 19, DIM, R4); }
            else if (run) txR(c, "waiting for frames", R - 20 * s, pt + 35 * s, 19, MUTE, R4);
            if (!run || target <= 0) { String e0 = "Every frame's time, live, while a game runs"; tx(c, e0, (L + R) / 2 - tw(e0, 21, R4) / 2, pt + 92 * s, 21, MUTE, R4); }
            else {
            float gl = L + 20 * s, gr = R - 110 * s, gT = pt + 48 * s, gB = pb - 14 * s; double hi = tgt * 2.5;
            p.setColor(S3); c.drawRect(gl, gB, gr, gB + 1.5f * s, p);
            float y2 = gB - (float) (tgt * 2 / hi) * (gB - gT); p.setColor(S2); c.drawRect(gl, y2, gr, y2 + 1.5f * s, p);
            tx(c, String.format("%.0f ms", tgt * 2), gr + 14 * s, y2 + 7 * s, 18, MUTE, MONO);
            float y1 = gB - (float) (tgt / hi) * (gB - gT);
            for (float dx = gl; dx < gr; dx += 16 * s) { p.setColor(0xFF6E6E6E); c.drawRect(dx, y1, Math.min(gr, dx + 8 * s), y1 + 2 * s, p); }
            tx(c, String.format("%.1f", tgt), gr + 14 * s, y1 + 7 * s, 18, DIM, MONO);
            if (have) {
                float step = (gr - gl) / 126;
                path.reset();
                for (int i = 0; i < k; i++) { float px = gr - (k - 1 - i) * step, py = gB - (float) (Math.min(fv[i], hi) / hi) * (gB - gT); if (i == 0) path.moveTo(px, py); else path.lineTo(px, py); }
                st.setColor(ACC); st.setStrokeWidth(3 * s); st.setStrokeJoin(android.graphics.Paint.Join.ROUND); c.drawPath(path, st);
                path.lineTo(gr, gB); path.lineTo(gr - (k - 1) * step, gB); path.close(); long fk = 1L << 61 | ACC & 0xFFFFFFL; android.graphics.Shader fs = cardSh.get(fk); // filled below the line, as the app's charts
                if (fs == null) cardSh.put(fk, fs = new android.graphics.LinearGradient(0, gT, 0, gB, 0x40000000 | ACC & 0xFFFFFF, ACC & 0xFFFFFF, android.graphics.Shader.TileMode.CLAMP));
                p.setColor(0xFF000000); p.setShader(fs); c.drawPath(path, p); p.setShader(null);
                for (int i = 0; i < k; i++) if (fv[i] > bad) { float px = gr - (k - 1 - i) * step, py = gB - (float) (Math.min(fv[i], hi) / hi) * (gB - gT); p.setColor(HOT); c.drawCircle(px, py, 6 * s, p); }
            }
            }

            // CLOCKS: the four domains side by side, then what the governor did last
            float ct = 506 * s, cb = 700 * s; card(c, L, ct, R, cb, "Clocks");
            String[] lbl = {"Little cores", "Mid cores", "Big cores", "GPU"}; float cg = 36 * s, cw = (R - L - 40 * s - 3 * cg) / 4;
            for (int i = 0; i < 4 && i < doms.size(); i++) {
                Dom d = doms.get(i); float top = d.f[d.top] / (d.gpu ? 1e6f : 1e3f), l = L + 20 * s + i * (cw + cg), r = l + cw;
                barA[i] = Math.min(1, cur[i] / top); capA[i] = Math.min(1, capK[i] / top);
                tx(c, lbl[i], l, ct + 66 * s, 20, DIM, R6);
                if (d.parkEff() > 0) txR(c, d.parkEff() + " off", r, ct + 66 * s, 18, ORANGE, R6);
                float w = tx(c, String.valueOf(cur[i]), l, ct + 112 * s, 38, WHITE, MONOB); tx(c, "MHz", l + w + 8 * s, ct + 112 * s, 17, MUTE, R4);
                bar(c, l, r, ct + 128 * s, barA[i], capA[i], ACC);
                tx(c, Math.round(d.util * 100) + "% busy", l, ct + 172 * s, 19, d.util >= 0.85 ? WHITE : DIM, R4);
                txR(c, "limit " + capK[i], r, ct + 172 * s, 19, clocksOwned && d.refused() ? HOT : DIM, MONO); // the limit the kernel enforces now (read back); red = it refused the governor's cap
            }
            // WHAT IT'S DOING: the last 3 actions in plain words, newest on top and brightest, coloured badge per kind
            float at = 714 * s, ab = 862 * s; card(c, L, at, R, ab, "What it's doing");
            if (actN == 0) tx(c, fit(learning(), 24, R6, R - L - 36 * s), L + 20 * s, at + 86 * s, 23, DIM, R4);
            if (actN != actSeen) { if (actSeen >= 0 && !dim) actAnimAt = ms; actSeen = actN; } // a new action: the list moves down one row, the new one fades in on top
            float ak = Math.min(1, (ms - actAnimAt) / 380f), ae = 1 - (1 - ak) * (1 - ak) * (1 - ak); if (ak < 1) animUntil = Math.max(animUntil, ms + 40);
            c.save(); c.clipRect(L, at + 47 * s, R, ab - 2 * s);
            for (int n = 0; n < 4 && n < actN; n++) { if (n == 3 && ak >= 1) break; // the 4th row only while it slides out
                int j = Math.floorMod(actN - 1 - n, actMsg.length); float ly = at + 68 * s + n * 33 * s - (1 - ae) * 33 * s, fa = n == 0 ? ae : n == 3 ? 1 - ae : 1;
                boolean fresh = n == 0 && ms - actAt < 10000; int col = kindCol(actKind[j]);
                badge(c, L + 34 * s, ly - 9 * s, n == 0 ? 13 * s : 10 * s, actKind[j], alpha(n == 0 ? col | 0xFF000000 : (col & 0x00FFFFFF) | 0x88000000, fa));
                float tw0 = txR(c, actTime[j], R - 18 * s, ly, 18, alpha(MUTE, fa), MONO);
                tx(c, fit(actMsg[j], n == 0 ? 25 : 21, n == 0 ? R6 : R4, R - L - 90 * s - tw0), L + 58 * s, ly, n == 0 ? 25 : 21, alpha(fresh ? WHITE : n == 0 ? 0xFFD0D0D0 : DIM, fa), n == 0 ? R6 : R4);
            }
            c.restore();
        }
        int actSeen = -1; long actAnimAt;
        int kindCol(char k) { return k == 'u' ? ORANGE : k == 'd' ? OK : k == 'p' ? 0xFF5AC8FA : k == 'w' ? ORANGE : k == 'b' ? 0xFFBF5AF2 : k == 'h' ? HOT : DIM; }
        // a coloured dot with a white mark: arrow up (sped up / cores on), arrow down (slowed / cores off), bars (held back), ! (heat)
        void badge(android.graphics.Canvas c, float cx, float cy, float r, char k, int col) {
            p.setColor(col); c.drawCircle(cx, cy, r, p); p.setColor(0xFF000000); path.reset(); float h = r * 0.55f;
            if (k == 'u' || k == 'w') { path.moveTo(cx, cy - h); path.lineTo(cx + h, cy + h * 0.6f); path.lineTo(cx - h, cy + h * 0.6f); path.close(); c.drawPath(path, p); }
            else if (k == 'd' || k == 'p') { path.moveTo(cx, cy + h); path.lineTo(cx + h, cy - h * 0.6f); path.lineTo(cx - h, cy - h * 0.6f); path.close(); c.drawPath(path, p); }
            else if (k == 'b') { c.drawRect(cx - h * 0.8f, cy - h, cx - h * 0.25f, cy + h, p); c.drawRect(cx + h * 0.25f, cy - h, cx + h * 0.8f, cy + h, p); }
            else if (k == 'h') { c.drawRect(cx - h * 0.18f, cy - h, cx + h * 0.18f, cy + h * 0.35f, p); c.drawCircle(cx, cy + h * 0.75f, h * 0.2f, p); }
            else c.drawCircle(cx, cy, h * 0.35f, p);
        }
        @Override protected void onDraw(android.graphics.Canvas c) {
            s = Math.min(getWidth() / 1240f, getHeight() / 1080f); hn = 0; cv = c;
            if (galTopV != null && !(tab == 1 && sub == 6)) { Runnable gc = galTopClose; if (gc != null) ui.post(gc); } // v5.6 bug fix: left the Gallery (back to the game, another tab): the top-screen picture goes too
            long ms = System.currentTimeMillis(); float W = getWidth(), H = getHeight();
            if (vFor == null) vLoad();
            float vk = vMixV; // v5.8: 0 = Thor Manager, 1 = Top screen views, between = cross-fading
            int vsc = c.getSaveCount();
            if (vk > 0) try { viewsBg(c, W, H, ms); } catch (Throwable t) { c.restoreToCount(vsc); vFail(t); vk = 0; }
            if (vk < 1) { if (vk > 0) c.saveLayerAlpha(0, 0, W, H, Math.round(255 * (1 - vk))); if (Deck.page > 0 && !vOn) { ty = 0; Deck.draw(this, c, W, H, ms); } else manager(c, ms); if (vk > 0) c.restore(); }
            if (vOn || vk > 0) { if (vOn) hn = 0; try { viewsTop(c, W, H, ms, vk); } catch (Throwable t) { c.restoreToCount(vsc); vFail(t); } } // once views are picked only their buttons answer
            drawFly(c, ms); drawBack(c, ms); // over everything, in view coordinates (the button rect is stored as a hit rect)
            if (vDirty) vApply();
            if (animUntil > ms + 20 && nextRunAt > ms + 40 && (ms - touchAt < 5000 || vOn && ms - vCtlAt < 6000)) { ui.removeCallbacks(this); ui.postDelayed(this, 16); nextRunAt = ms + 16; } // a spring started in this frame: 60 fps now, not at the next 1 s tick (it crept one step a second)
        }
        long nextRunAt; android.graphics.Shader amb; int ambC, ambW;
        void manager(android.graphics.Canvas c, long ms) {
            float L = 36 * s, R = getWidth() - 36 * s, mid = getWidth() / 2f;
            c.drawColor(0xFF000000);
            if (!dim) { int lc = sPkg != null && Math.max(cpuT, gpuT) >= tempLimit() - 2 ? ORANGE : ACC; // the app's one soft light over the page; amber while the Thor holds itself under the heat limit
                if (amb == null || ambC != lc || ambW != getWidth()) { ambC = lc; ambW = getWidth(); amb = new android.graphics.RadialGradient(ambW * 0.24f, -120 * s, 760 * s, new int[]{(lc == ORANGE ? 0x34000000 : 0x1E000000) | lc & 0xFFFFFF, lc & 0xFFFFFF}, null, android.graphics.Shader.TileMode.CLAMP); }
                p.setColor(0xFF000000); p.setShader(amb); c.drawRect(0, 0, ambW, 700 * s, p); p.setShader(null); }
            float rise = Math.max(0, 1 - (ms - openAt) / 450f); rise = rise * rise * rise; c.save(); c.translate(0, rise * 48 * s);
            // header: the game on the left, battery / power / time on the right
            String pkg = sPkg != null ? sPkg : vis[0]; boolean game = pkg != null && !isHome(pkg);
            float x = chip(c, R, 50 * s, "", clockText(now()), WHITE, 21);
            x = chip(c, x - 8 * s, 50 * s, "", watt, WHITE, 21);
            x = chip(c, x - 8 * s, 50 * s, "Battery", batt, WHITE, 21);
            if (replayWanted()) x = chip(c, x - 8 * s, 50 * s, "", ((ms / 1000) % 2 == 0 ? "\u25CF" : "\u25CB") + " Live", HOT, 21); // instant replay recording (blinks with the 1 s redraw)
            float mk = dim ? 0 : Math.max(0, 1 - (ms - openAt) / 900f); if (mk > 0) animUntil = Math.max(animUntil, ms + 40); mark(c, L, 14 * s, 50 * s, mk * mk * mk);
            { String gt = fit(game ? gameTitle(pkg) : "Thor Manager", 34, R7, x - L - 88 * s); tx(c, gt, L + 66 * s, 53 * s, 34, 0xFF5C5C62, R7); tx(c, gt, L + 66 * s, 51 * s, 34, WHITE, R7); } // the title stands a hair off the black
            if (tab != lastTab || sub != lastSub) { if (lastTab != -9) { pageAt = ms; pageDir = tab != lastTab ? (tab == 1 ? 1 : -1) : sub > lastSub ? 1 : -1; animUntil = ms + 300; } lastTab = tab; lastSub = sub; }
            float pk = dim ? 1 : Math.min(1, (ms - pageAt) / 280f), pe = 1 - (1 - pk) * (1 - pk) * (1 - pk); boolean anim = pk < 1; // v5.0: pages slide 40 px and fade in
            if (anim) { c.saveLayerAlpha(0, 70 * s, getWidth(), 870 * s, (int) (255 * pe)); c.translate(pageDir * (1 - pe) * 40 * s, 0); }
            if (tab == 1) gameTab(c, L, R, pkg, game);
            else monitor(c, L, R, ms);
            if (anim) c.restore();
            // buttons: Close <game> (red outline) and Hide (white, like the app's buttons); pressed = dimmed
            // per-game choices: refresh rate (live) and resolution (next launch); white = this game's setting
            float sT = 874 * s, sB = 946 * s, sy = (sT + sB) / 2 + 8 * s;
            if (tab == 1) seg(c, L, sT, R, sB, sy, "Back to monitor", false, 2);
            else { // Game settings, then the game tools (dim without a game)
                float gw = 236 * s, tw1 = (R - L - gw - 6 * 8 * s) / 6; seg(c, L, sT, L + gw, sB, sy, "Game settings", false, 2); // v5.8: + Views (Top screen views); + Apps, Guide (Deck)
                boolean rpOn = "on".equals(user.getProperty("replay", "off"));
                String[] tl = {wantPause != paused || pauseBusy ? (wantPause ? "Pausing" : "Resuming") : paused ? "Resume" : "Pause", "Screenshot", rpOn ? "Save clip" : "Replay off", "Views", "Apps", "Guide"};
                for (int i = 0; i < 6; i++) { float l = L + gw + 8 * s + i * (tw1 + 8 * s), r = l + tw1; int id = i < 4 ? 4 + i : 346 + i; boolean en = i >= 3 || game && (i != 0 || sPkg != null), lit = i == 0 && paused || i == 4 && (Deck.active() || Deck.over != null), down = pressed == id;
                    pushPress(c, id, l, sT, r, sB); if (lit) sheen(c, l, sT, r, sB, 20); else if (en) raised(c, l, sT, r, sB, 20, down); else rr(c, l, sT, r, sB, 20, S1, 0);
                    int col = lit ? INK : !en ? MUTE : i == 2 && rpOn ? ORANGE : WHITE; float iw = 24 * s, cx = (l + r) / 2, icy = sT + 25 * s; String t = fit(tl[i], 19, R7, tw1 - 10 * s);
                    if (i < 4) tool(c, i == 0 ? (paused ? 'r' : 'p') : i == 1 ? 'c' : i == 3 ? 'v' : 'o', cx, icy, iw, col, i == 2 && rpOn && en); else Deck.icon(c, p, path, i == 4 ? 'a' : 'g', cx, icy, 26 * s, col);
                    tx(c, t, cx - tw(t, 19, R7) / 2, sT + 60 * s, 19, col, R7);
                    c.restore(); if (en) reg(l, sT, r, sB, id); }
            }
            float bt = 960 * s, bb = getHeight() - 30 * s, cy = (bt + bb) / 2 + 11 * s;
            if (tab == 1) { // Restart applies the game settings
                String rl2 = game ? fit("Restart " + appName(pkg), 30, R7, mid - L - 60 * s) : "No game";
                pushPress(c, 3, L, bt, mid - 8 * s, bb); raised(c, L, bt, mid - 8 * s, bb, 22, pressed == 3);
                tx(c, rl2, (L + mid - 8 * s) / 2 - tw(rl2, 30, R7) / 2, cy, 30, game ? WHITE : MUTE, R7); c.restore(); if (game) reg(L, bt, mid - 8 * s, bb, 3);
            } else {
                String cl = game ? fit("Close " + appName(pkg), 30, R7, mid - L - 60 * s) : "No game";
                pushPress(c, 0, L, bt, mid - 8 * s, bb); rr(c, L, bt, mid - 8 * s, bb, 22, !game ? S1 : pressed == 0 ? 0xFF3A1512 : 0xFF260F0D, 0); if (game) lit(c, L, bt, mid - 8 * s, bb, 22); // red tint, not an outline
                tx(c, cl, (L + mid - 8 * s) / 2 - tw(cl, 30, R7) / 2, cy, 30, game ? 0xFFFF7A70 : MUTE, R7); c.restore(); if (game) reg(L, bt, mid - 8 * s, bb, 0);
            }
            pushPress(c, 1, mid + 8 * s, bt, R, bb); rr(c, mid + 8 * s, bt, R, bb, 22, ACC, 0); reg(mid + 8 * s, bt, R, bb, 1);
            tx(c, "Hide", (mid + 8 * s + R) / 2 - tw("Hide", 30, R7) / 2, cy, 30, INK, R7); c.restore();
            toastDraw(c, ms, 792 * s);
            c.restore();
        }
        void toastDraw(android.graphics.Canvas c, long ms, float t0) { final float L = 36 * s, R = getWidth() - 36 * s;
            String ts = toast; long ta = System.currentTimeMillis() - toastAt;
            if (ts != null && ta < 3000) { // confirmation banner over the page, just above the buttons: pops up (slight overshoot), fades out
                if (ta < 260 || ta > 2740) animUntil = ms + 40;
                float in = Math.min(1, ta / 260f) - 1, sc = 1 + in * in * (2.4f * in + 1.4f), out = Math.min(1, (3000 - ta) / 260f);
                String t = fit(ts, 24, R6, R - L - 80 * s); float w = tw(t, 24, R6) + 64 * s, l = (L + R) / 2 - w / 2, b0 = t0 + 64 * s;
                c.saveLayerAlpha(l - 20 * s, t0 - 20 * s, l + w + 20 * s, b0 + 20 * s, (int) (255 * Math.min(1, Math.max(0, out)))); c.scale(sc, sc, (L + R) / 2, (t0 + b0) / 2);
                rr(c, l, t0, l + w, b0, 32, ACC, 0); tx(c, t, l + 32 * s, (t0 + b0) / 2 + 8 * s, 24, INK, R6); c.restore();
            }
        }

        // ---------------- Top screen views (v5.8; mirrors: see scInit). vOn = this game shows views in Thor Manager's place, vEdit = the picker
        boolean vOn, vEdit, vDirty = true, vHint, vSb, vMoved; float vMixV, vAX, vAY, eL, eT, eR, eB; String vFor; long vLoadAt, vCtlAt, vCoverAt, vParN;
        final List<float[]> vReg = new ArrayList<>(); List<float[]> vBak = new ArrayList<>(); float[][] vDst = new float[0][]; float[] vOrig;
        final Object[] vm = new Object[5]; final List<Object> vOld = new ArrayList<>(); int vSel = -1, vMode, vCorner; android.graphics.Shader vShade; float vShadeH;
        boolean vArr; float vGx = -1, vGy = -1, vD0, vMX0, vMY0; final android.graphics.Path vHoles = new android.graphics.Path(); // v5.8.1 vArr = moving/resizing views on the bottom screen; guides; pinch start
        int vFwd = -1; float[] vFwdM; boolean vFwdLogged, vTight; // v5.9 the view a finger is playing on (-1 none) and its mapping; vTight = views leave no black space to tap
        static Method vriGet, vriSc;
        static final float VMIN = 0.05f; // the smallest view: 5% of the top screen each way (~96 x 54 px)
        static final float[][] VPRE = {{0, 0, .26f, .32f}, {.74f, 0, .26f, .32f}, {0, .68f, .26f, .32f}, {.74f, .68f, .26f, .32f}, {.3f, .3f, .4f, .4f}, {0, 0, 1, 1}};
        static final String[] VPRE_N = {"Top left", "Top right", "Bottom left", "Bottom right", "Centre", "Whole screen"};
        static float clamp01(float v) { return Math.max(0, Math.min(1, v)); }
        static void vFit(float[] r) { r[2] = Math.max(VMIN, Math.min(1, r[2])); r[3] = Math.max(VMIN, Math.min(1, r[3])); r[0] = Math.max(0, Math.min(1 - r[2], r[0])); r[1] = Math.max(0, Math.min(1 - r[3], r[1])); }
        static List<float[]> vCopy(List<float[]> l) { List<float[]> o = new ArrayList<>(); for (float[] r : l) o.add(r.clone()); return o; }
        static boolean vSame(float[][] a, float[][] b) { if (a.length != b.length) return false; for (int i = 0; i < a.length; i++) for (int j = 0; j < 4; j++) if (Math.abs(a[i][j] - b[i][j]) > 0.5f) return false; return true; }
        String vPkg() { String pk = sPkg != null ? sPkg : vis[0]; return pk != null && !isHome(pk) ? pk : null; } // no game: one set for everything else
        void vLoad() { // views and the last choice (views / Thor Manager) of the game in front; emulators + launchers per game (GAME_KEYS)
            String pk = vPkg(), id = gameMap(pk == null ? "views" : pk + ".views"); if (id.equals(vFor)) return; boolean first = vFor == null; vFor = id;
            vReg.clear(); vReg.addAll(vParse(user.getProperty(pk == null ? "views" : pk + ".views")));
            boolean on = !vReg.isEmpty() && "views".equals(user.getProperty(pk == null ? "vmode" : pk + ".vmode"));
            vEdit = false; vArr = false; vSel = -1; vMode = 0; vFwd = -1;
            if (on && first) vMixV = 1; // opened straight onto the views: Thor Manager's own fade-in is enough
            if (on != vOn) { vOn = on; vCtlAt = on ? System.currentTimeMillis() : 0; vHint = on; }
            vCoverAt = on ? System.currentTimeMillis() : 0; vDirty = true; kick(); }
        void vSave() { String pk = vPkg(); reqQ.add(new String[]{pk, "views", vReg.isEmpty() ? "off" : vFormat(vReg)}); reqQ.add(new String[]{pk, "vmode", vOn && !vReg.isEmpty() ? "views" : "off"}); }
        // 7 Views (Thor Manager), 320-322 the views' buttons (323 Move & resize), 330-335 presets, 336 remove, 337 clear, 338 cancel, 339 done,
        // 340-342 Move & resize: Auto layout, Cancel, Done; 324 the handle (views cover the screen)
        void vPress(int b) {
            long now = System.currentTimeMillis();
            vFwd = -1;
            if (b == 324) { vCtlAt = now; kick(); return; } // the handle (views cover the whole screen): show the buttons
            if (b == 7) { vBak = vCopy(vReg); vOn = true; vHint = true; vCtlAt = now; if (vReg.isEmpty()) { vEdit = true; vSel = -1; } else vSave(); }
            else if (b == 320) { vOn = false; vEdit = false; vArr = false; vCtlAt = 0; vSave(); } // Thor Manager again (remembered for this game)
            else if (b == 321) { vBak = vCopy(vReg); vEdit = true; vArr = false; vSel = -1; }
            else if (b == 322) { vCtlAt = 0; dashButton(false); return; } // Hide, as Thor Manager's own Hide
            else if (b == 323) { if (vReg.isEmpty()) return; vBak = vCopy(vReg); vArr = true; vEdit = false; vSel = -1; vMode = 0; vCtlAt = 0; vHint = false; vFreeze(); }
            else if (b == 340) { for (float[] r : vReg) r[6] = 0; vSel = -1; vCoverAt = now; } // Auto layout: placements dropped (Move & resize stays open)
            else if (b == 341 || b == 342) { if (b == 341) { vReg.clear(); vReg.addAll(vBak); } vArr = false; vSel = -1; vMode = 0; vGx = vGy = -1; vCtlAt = now; if (b == 342) vSave(); }
            else if (b >= 330 && b < 336) { float[] r = VPRE[b - 330], o = vNew(r[0], r[1], r[2], r[3]); if (vReg.size() >= 4) { int i = vSel >= 0 ? vSel : 3; float[] old = vReg.get(i); o[4] = old[4]; o[5] = old[5]; o[6] = old[6]; vReg.set(i, o); vSel = i; } else { vReg.add(o); vSel = vReg.size() - 1; } }
            else if (b == 336) { if (vSel >= 0 && vSel < vReg.size()) vReg.remove(vSel); vSel = -1; }
            else if (b == 337) { vReg.clear(); vSel = -1; }
            else if (b == 338 || b == 339) { if (b == 338) { vReg.clear(); vReg.addAll(vBak); } else if (getWidth() > 0) { topSize(); vFill(vReg, topW, topH, getWidth(), getHeight(), 14 * s); } vEdit = false; vSel = -1; vMode = 0;
                if (vReg.isEmpty()) { vOn = false; vCtlAt = 0; } else vCtlAt = now; if (b == 339) vSave(); }
            if (b == 7 || b == 321 || b == 338 || b == 339) vCoverAt = now; // the new arrangement fades in from black while the mirrors move under it
            vDirty = true; animUntil = Math.max(animUntil, now + 300); kick(); }
        void vCmd(String v) { // tests: /dev/tt_views
            touchAt = System.currentTimeMillis();
            if (v.startsWith("set ")) { vReg.clear(); vReg.addAll(vParse(v.substring(4))); vSel = -1; vDirty = true; kick(); return; }
            int id = "on".equals(v) ? 7 : "off".equals(v) ? 320 : "edit".equals(v) ? 321 : "done".equals(v) ? 339 : "cancel".equals(v) ? 338 : "ctl".equals(v) ? -2
                : "arrange".equals(v) ? 323 : "auto".equals(v) ? 340 : "acancel".equals(v) ? 341 : "adone".equals(v) ? 342 : -1;
            if (id == -2) { vCtlAt = touchAt; kick(); } else if (id >= 0) press(id); }
        boolean vTouch(android.view.MotionEvent e, int a, int b) {
            long now = System.currentTimeMillis(); float x = e.getX(), y = e.getY();
            if (vArr) return vArrTouch(e, a, b, x, y);
            if (!vEdit) { // v5.9: a finger on a view plays the game there (top screen, same spot); the black space shows or hides the buttons
                if (vFwd >= 0) { if (vFwdM != null) injectTop(e, vFwdM); if (a == 1 || a == 3) vFwd = -1; return true; } // until it lifts, everything the finger does goes to the top screen
                if (b >= 0) { vCtlAt = now; return false; }
                if (a == 0) { int n = Math.min(vReg.size(), vDst.length), at = -1;
                    for (int i = n - 1; i >= 0; i--) { float[] d = vDst[i]; if (x >= d[0] && x <= d[2] && y >= d[1] && y <= d[3]) { at = i; break; } } // top-most first (later views lie over earlier)
                    if (at >= 0) { topSize(); vFwd = at; vFwdM = vMap(vReg.get(at), vDst[at], topW, topH); injectTop(e, vFwdM);
                        if (!vFwdLogged) { vFwdLogged = true; log("views: touch on view " + (at + 1) + " -> top " + Math.round(vTopX(vFwdM, x, topW)) + "," + Math.round(vTopY(vFwdM, y, topH))); }
                        if (now - vCtlAt < 4000) { vCtlAt = 0; vHint = false; kick(); } return true; } // playing: the buttons get out of the way
                    boolean shown = now - vCtlAt < 4000; vCtlAt = shown ? 0 : now; if (shown) vHint = false; kick(); }
                return true; }
            float ew = eR - eL, eh = eB - eT;
            if (a == 0) { vMode = 0; if (b >= 0 || ew <= 0) return false; vAX = x; vAY = y; vMoved = false;
                if (x < eL || x > eR || y < eT || y > eB) { vSel = -1; kick(); return true; }
                float hr = 46 * s; // corner handles of the picked view first, then the views (top-most first), then a new view
                if (vSel >= 0 && vSel < vReg.size()) { float[] r = vReg.get(vSel);
                    for (int k = 0; k < 4; k++) { float cx = eL + (r[0] + (k % 2) * r[2]) * ew, cy = eT + (r[1] + (k / 2) * r[3]) * eh; if (Math.abs(x - cx) < hr && Math.abs(y - cy) < hr) { vMode = 3; vCorner = k; vOrig = r.clone(); kick(); return true; } } }
                for (int i = vReg.size() - 1; i >= 0; i--) { float[] r = vReg.get(i);
                    if (x >= eL + r[0] * ew - 8 * s && x <= eL + (r[0] + r[2]) * ew + 8 * s && y >= eT + r[1] * eh - 8 * s && y <= eT + (r[1] + r[3]) * eh + 8 * s) { vSel = i; vMode = 2; vOrig = r.clone(); kick(); return true; } }
                if (vReg.size() < 4) { float nx = clamp01((x - eL) / ew), ny = clamp01((y - eT) / eh); vReg.add(vNew(nx, ny, 0, 0)); vSel = vReg.size() - 1; vMode = 1; vOrig = new float[]{nx, ny}; }
                else vSel = -1;
                kick(); return true; }
            if (vMode == 0) return false;
            if (vSel < 0 || vSel >= vReg.size()) { vMode = 0; return true; }
            float dx = (x - vAX) / ew, dy = (y - vAY) / eh; if (Math.abs(x - vAX) + Math.abs(y - vAY) > 14 * s) vMoved = true;
            float[] r = vReg.get(vSel);
            if (vMode == 1) { float cx = clamp01((x - eL) / ew), cy = clamp01((y - eT) / eh); r[0] = Math.min(vOrig[0], cx); r[1] = Math.min(vOrig[1], cy); r[2] = Math.abs(cx - vOrig[0]); r[3] = Math.abs(cy - vOrig[1]); }
            else if (vMode == 2) { r[0] = Math.max(0, Math.min(1 - r[2], vOrig[0] + dx)); r[1] = Math.max(0, Math.min(1 - r[3], vOrig[1] + dy)); }
            else { // corner 0 top-left, 1 top-right, 2 bottom-left, 3 bottom-right; the opposite corner stays put
                float l = vOrig[0], t = vOrig[1], r2 = vOrig[0] + vOrig[2], b2 = vOrig[1] + vOrig[3];
                if (vCorner % 2 == 0) l = Math.max(0, Math.min(r2 - VMIN, l + dx)); else r2 = Math.min(1, Math.max(l + VMIN, r2 + dx));
                if (vCorner < 2) t = Math.max(0, Math.min(b2 - VMIN, t + dy)); else b2 = Math.min(1, Math.max(t + VMIN, b2 + dy));
                r[0] = l; r[1] = t; r[2] = r2 - l; r[3] = b2 - t; }
            if (a == 1 || a == 3) { if (vMode == 1) { if (!vMoved || r[2] < VMIN / 2 || r[3] < VMIN / 2) { vReg.remove(vSel); vSel = -1; } else vFit(r); } vMode = 0; }
            animUntil = Math.max(animUntil, now + 60); kick(); return true; }
        // ---- v5.8.1 Move & resize: the views themselves are dragged on the bottom screen; a corner or two fingers resize (shape kept)
        void vFreeze() { // every view gets a placement where it is now, so moving one never reshuffles the others
            float W = getWidth(), H = getHeight(); if (W <= 0) return; vGeom(W, H);
            for (int i = 0; i < Math.min(vReg.size(), vDst.length); i++) { float[] r = vReg.get(i); if (r[6] <= 0) vSetPl(i, vDst[i][0], vDst[i][1], vDst[i][2] - vDst[i][0], W, H); } }
        void vSetPl(int i, float l, float t, float w, float W, float H) { float[] r = vReg.get(i); r[4] = clamp01(l / W); r[5] = clamp01(t / H); r[6] = Math.max(0.02f, Math.min(1, w / W)); }
        float vSnapX(float l, float w, float W, float thr) { // left, centre or right edge onto the screen's edges/centre or another view's; sets the guide
            float m = 14 * s, best = thr, dl = 0; vGx = -1; List<Float> ts = new ArrayList<>(java.util.Arrays.asList(0f, m, W / 2, W - m, W));
            for (int j = 0; j < vDst.length; j++) if (j != vSel) { ts.add(vDst[j][0]); ts.add(vDst[j][2]); ts.add((vDst[j][0] + vDst[j][2]) / 2); }
            for (float tg : ts) for (float e : new float[]{l, l + w / 2, l + w}) if (Math.abs(tg - e) < best) { best = Math.abs(tg - e); dl = tg - e; vGx = tg; }
            return l + dl; }
        float vSnapY(float t, float h, float H, float thr) {
            float m = 14 * s, best = thr, dt = 0; vGy = -1; List<Float> ts = new ArrayList<>(java.util.Arrays.asList(0f, m, H / 2, H - m, H));
            for (int j = 0; j < vDst.length; j++) if (j != vSel) { ts.add(vDst[j][1]); ts.add(vDst[j][3]); ts.add((vDst[j][1] + vDst[j][3]) / 2); }
            for (float tg : ts) for (float e : new float[]{t, t + h / 2, t + h}) if (Math.abs(tg - e) < best) { best = Math.abs(tg - e); dt = tg - e; vGy = tg; }
            return t + dt; }
        boolean vArrTouch(android.view.MotionEvent e, int a, int b, float x, float y) {
            float W = getWidth(), H = getHeight(); long now = System.currentTimeMillis(); if (W <= 0) return true;
            int n = Math.min(vReg.size(), vDst.length);
            if (a == 0) { vMode = 0; vGx = vGy = -1; if (b >= 0) return false; // the bar's buttons work as usual
                float hr = 54 * s; int at = -1;
                if (vSel >= 0 && vSel < n) { float[] d = vDst[vSel]; for (int k = 0; k < 4; k++) { float cx = k % 2 == 0 ? d[0] : d[2], cy = k < 2 ? d[1] : d[3]; if (Math.abs(x - cx) < hr && Math.abs(y - cy) < hr) { vMode = 3; vCorner = k; at = vSel; break; } } }
                if (at < 0) for (int i = n - 1; i >= 0; i--) { float[] d = vDst[i]; if (x >= d[0] && x <= d[2] && y >= d[1] && y <= d[3]) { at = i; vMode = 2; break; } } // top-most first
                if (at < 0) { vSel = -1; kick(); return true; }
                vFreeze(); if (at != vReg.size() - 1) { vReg.add(vReg.remove(at)); at = vReg.size() - 1; vGeom(W, H); } // the one touched comes to the front
                vSel = at; vOrig = vDst[vSel].clone(); vAX = x; vAY = y; kick(); return true; }
            if (a == 5) { if (vSel >= 0 && vSel < n && e.getPointerCount() >= 2) { vMode = 4; vGx = vGy = -1; vOrig = vDst[vSel].clone(); // a second finger: pinch
                    vD0 = (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)); vMX0 = (e.getX(0) + e.getX(1)) / 2; vMY0 = (e.getY(0) + e.getY(1)) / 2; } return true; }
            if (vMode == 0) return false; // not dragging: a release over a bar button presses it as usual
            if (a == 6) { if (vMode == 4) vMode = 0; return true; } // a finger left the pinch: the other does nothing until lifted (no jump)
            if (a == 1 || a == 3) { vMode = 0; vGx = vGy = -1; animUntil = Math.max(animUntil, now + 300); kick(); return true; }
            if (a != 2 || vSel < 0 || vSel >= n || vOrig == null) return true;
            float[] o = vOrig; float ow = o[2] - o[0], oh = o[3] - o[1], asp = ow / Math.max(1, oh), thr = 16 * s;
            float maxW = Math.min(W, H * asp), minW = Math.min(maxW, Math.max(96 * s, 96 * s * asp)); // smallest: 96 px on the short side
            if (vMode == 2) { float l = vSnapX(o[0] + x - vAX, ow, W, thr), t = vSnapY(o[1] + y - vAY, oh, H, thr);
                vSetPl(vSel, Math.max(0, Math.min(W - ow, l)), Math.max(0, Math.min(H - oh, t)), ow, W, H); }
            else if (vMode == 3) { // the opposite corner stays put; the finger sets the size along whichever side it pulls further
                float dx = vCorner % 2 == 0 ? -1 : 1, dy = vCorner < 2 ? -1 : 1, ax = dx < 0 ? o[2] : o[0], ay = dy < 0 ? o[3] : o[1];
                float room = Math.min(dx > 0 ? W - ax : ax, (dy > 0 ? H - ay : ay) * asp), w = Math.max((x - ax) * dx, (y - ay) * dy * asp);
                w = Math.max(Math.min(minW, room), Math.min(room, w));
                float fx = vSnapX(ax + dx * w, 0, W, thr), ws = (fx - ax) * dx; if (vGx >= 0 && ws >= Math.min(minW, room) && ws <= room) w = ws; else vGx = -1;
                if (vGx < 0) { float h0 = w / asp, fy = vSnapY(ay + dy * h0, 0, H, thr), hs = (fy - ay) * dy; if (vGy >= 0 && hs * asp >= Math.min(minW, room) && hs * asp <= room) w = hs * asp; else vGy = -1; } else vGy = -1;
                float h = w / asp; vSetPl(vSel, dx > 0 ? ax : ax - w, dy > 0 ? ay : ay - h, w, W, H); }
            else if (vMode == 4) { if (e.getPointerCount() < 2) return true;
                float d = (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)), w = Math.max(minW, Math.min(maxW, ow * d / Math.max(1, vD0))), h = w / asp;
                float cx = (o[0] + o[2]) / 2 + (e.getX(0) + e.getX(1)) / 2 - vMX0, cy = (o[1] + o[3]) / 2 + (e.getY(0) + e.getY(1)) / 2 - vMY0;
                vSetPl(vSel, Math.max(0, Math.min(W - w, cx - w / 2)), Math.max(0, Math.min(H - h, cy - h / 2)), w, W, H); }
            vDirty = true; animUntil = Math.max(animUntil, now + 60); kick(); return true; }
        void arrange(android.graphics.Canvas c, float W, float H, long ms) { // outlines, size, handles, guides; the bar hides while a finger drags
            int n = Math.min(vReg.size(), vDst.length);
            for (int i = 0; i < n; i++) { float[] d = vDst[i], r = vReg.get(i); boolean sel = i == vSel;
                st.setColor(sel ? ACC : alpha(WHITE, 0.75f)); st.setStrokeWidth((sel ? 4 : 2.5f) * s); c.drawRoundRect(d[0], d[1], d[2], d[3], 18 * s, 18 * s, st);
                String nm = String.valueOf(i + 1); p.setColor(sel ? ACC : 0xD0000000); c.drawCircle(d[0] + 30 * s, d[1] + 30 * s, 17 * s, p); tx(c, nm, d[0] + 30 * s - tw(nm, 20, R7) / 2, d[1] + 37 * s, 20, sel ? INK : WHITE, R7);
                String z = String.format(Locale.US, "%.1fx", (d[2] - d[0]) / Math.max(1, r[2] * topW)); float zw = tw(z, 18, R6) + 18 * s;
                if (d[2] - d[0] > zw + 70 * s) { rr(c, d[2] - zw - 12 * s, d[3] - 40 * s, d[2] - 12 * s, d[3] - 12 * s, 14, 0xD0000000, 0); tx(c, z, d[2] - zw - 3 * s, d[3] - 19 * s, 18, WHITE, R6); }
                if (sel) for (int k = 0; k < 4; k++) { float cx = k % 2 == 0 ? d[0] : d[2], cy = k < 2 ? d[1] : d[3];
                    cx = Math.max(19 * s, Math.min(W - 19 * s, cx)); cy = Math.max(19 * s, Math.min(H - 19 * s, cy)); // a view against the edge: handles stay visible
                    p.setColor(0x80000000); c.drawCircle(cx, cy, 19 * s, p); p.setColor(WHITE); c.drawCircle(cx, cy, 15 * s, p); p.setColor(ACC); c.drawCircle(cx, cy, 10 * s, p); } }
            st.setColor(ACC); st.setStrokeWidth(2 * s); if (vGx >= 0) c.drawLine(vGx, 0, vGx, H, st); if (vGy >= 0) c.drawLine(0, vGy, W, vGy, st);
            float k = spring(80002, vMode == 0 ? 1000 : 0) / 1000f; if (k <= 0.01f) return;
            String hs = vSel >= 0 ? "Drag to move. Drag a corner or pinch to resize." : "Tap a view to move or resize it"; float hw = tw(hs, 21, R6) + 44 * s;
            c.saveLayerAlpha(0, 0, W, H, Math.round(255 * Math.min(1, k)));
            rr(c, W / 2 - hw / 2, 18 * s, W / 2 + hw / 2, 70 * s, 26, 0xF2161617, 0); lit(c, W / 2 - hw / 2, 18 * s, W / 2 + hw / 2, 70 * s, 26); tx(c, hs, W / 2 - hw / 2 + 22 * s, 51 * s, 21, WHITE, R6); c.restore();
            bar(c, W, H, new String[]{"Auto layout", "Cancel", "Done"}, new int[]{340, 341, 342}, 2, k, k > 0.6f); }
        void vGeom(float W, float H) { // the picker's picture of the top screen, and where each view goes on the bottom screen
            if (W <= 0) return; topSize(); eL = 24 * s; eR = W - 24 * s; eT = 24 * s; eB = eT + (eR - eL) * topH / topW;
            if (!vEdit) { float m = 14 * s; float[][] d = vPlace(vReg, topW, topH, W, H, m, 12 * s); if (!vSame(d, vDst)) { vDst = d; vDirty = true; vTight = vCover(d, W, H) > 0.92f; } } }
        void viewsBg(android.graphics.Canvas c, float W, float H, long ms) { // black with round holes; the mirrors lie under them
            vGeom(W, H); float rad = 18 * s; android.graphics.Path.Direction cw = android.graphics.Path.Direction.CW;
            vHoles.reset(); vHoles.setFillType(android.graphics.Path.FillType.WINDING); // holes as one union: EVEN_ODD filled the overlap of two views black
            if (vEdit) vHoles.addRoundRect(eL, eT, eR, eB, rad, rad, cw); else for (float[] r : vDst) vHoles.addRoundRect(r[0], r[1], r[2], r[3], rad, rad, cw);
            path.reset(); path.setFillType(android.graphics.Path.FillType.WINDING); path.addRect(0, 0, W, H, cw); path.op(vHoles, android.graphics.Path.Op.DIFFERENCE);
            p.setColor(0xFF000000); c.drawPath(path, p); path.setFillType(android.graphics.Path.FillType.WINDING);
            float k = vCoverAt == 0 ? 0 : 1 - Math.min(1, (ms - vCoverAt) / 280f);
            if (k > 0) { animUntil = Math.max(animUntil, ms + 40); p.setColor(alpha(0xFF000000, k * k * (3 - 2 * k)));
                if (vEdit) c.drawRect(eL, eT, eR, eB, p); else for (float[] r : vDst) c.drawRect(r[0], r[1], r[2], r[3], p); } }
        void viewsTop(android.graphics.Canvas c, float W, float H, long ms, float vk) {
            boolean lay = vk < 1; if (lay) c.saveLayerAlpha(0, 0, W, H, Math.round(255 * vk));
            if (vEdit) editor(c, W, H); else if (vArr) arrange(c, W, H, ms); else pill(c, W, H, ms);
            if (lay) c.restore(); }
        void pill(android.graphics.Canvas c, float W, float H, long ms) { // the views' buttons: a tap shows them, they go after 4 s
            boolean show = vOn && ms - vCtlAt < 4000; float k = spring(80001, show ? 1000 : 0) / 1000f;
            if (vOn && vTight && k < 0.5f) { float gw = 70 * s, gy = H - 18 * s; p.setColor(0x99000000); c.drawRoundRect(W / 2 - gw - 4 * s, gy - 9 * s, W / 2 + gw + 4 * s, gy + 9 * s, 9 * s, 9 * s, p); // a handle: the only way to the buttons when no black space is left
                p.setColor(alpha(WHITE, 0.7f * (1 - k * 2))); c.drawRoundRect(W / 2 - gw, gy - 5 * s, W / 2 + gw, gy + 5 * s, 5 * s, 5 * s, p); reg(W / 2 - 130 * s, H - 70 * s, W / 2 + 130 * s, H, 324); }
            if (k <= 0.01f) return;
            float t = bar(c, W, H, new String[]{"Thor Manager", "Edit views", "Move & resize", "Hide"}, new int[]{320, 321, 323, 322}, 0, k, vOn && k > 0.6f);
            if (vHint) { String hs = vTight ? "Touch a view to play there. Tap the handle at the bottom for these buttons" : "Touch a view to play there. Tap the black space to show or hide these buttons"; c.saveLayerAlpha(0, 0, W, H, Math.round(255 * Math.min(1, k))); tx(c, hs, W / 2 - tw(hs, 20, R4) / 2, t - 22 * s, 20, 0xFFBDBDBD, R4); c.restore(); } }
        float bar(android.graphics.Canvas c, float W, float H, String[] lb, int[] ids, int accI, float k, boolean live) { // a row of pill buttons at the bottom over a shade; returns its top
            int n = lb.length; float fs = 24, pad = 30 * s, h = 82 * s, gap = 6 * s, tot = 12 * s + (n - 1) * gap; float[] w = new float[n];
            for (int i = 0; i < n; i++) { w[i] = tw(lb[i], fs, R7) + pad * 2; tot += w[i]; }
            float b = H - 26 * s + (1 - k) * 36 * s, t = b - h, l = W / 2 - tot / 2;
            c.saveLayerAlpha(0, H - 230 * s, W, H, Math.round(255 * Math.min(1, k)));
            if (vShade == null || vShadeH != H) { vShadeH = H; vShade = new android.graphics.LinearGradient(0, H - 230 * s, 0, H, new int[]{0x00000000, 0xB0000000}, null, android.graphics.Shader.TileMode.CLAMP); }
            p.setShader(vShade); c.drawRect(0, H - 230 * s, W, H, p); p.setShader(null); // keeps the buttons readable over a bright game
            rr(c, l, t, l + tot, b, h / 2 / s, 0xF2161617, 0); lit(c, l, t, l + tot, b, h / 2 / s);
            float x = l + 6 * s;
            for (int i = 0; i < n; i++) { int id = ids[i]; float sl = x, sr = x + w[i]; pushPress(c, id, sl, t + 6 * s, sr, b - 6 * s);
                if (i == accI || pressed == id) rr(c, sl, t + 6 * s, sr, b - 6 * s, (h - 12 * s) / 2 / s, i == accI ? ACC : TONAL_DOWN, 0);
                tx(c, lb[i], sl + pad, (t + b) / 2 + 8.5f * s, fs, i == accI ? INK : WHITE, R7); c.restore();
                if (live) reg(sl, t, sr, b, id); x = sr + gap; }
            c.restore(); return t; }
        void vBtn(android.graphics.Canvas c, float l, float t, float r, float b, String txt, boolean en, int id) {
            pushPress(c, id, l, t, r, b); if (en) raised(c, l, t, r, b, 20, pressed == id); else rr(c, l, t, r, b, 20, 0xFF0E0E0E, 0);
            tx(c, txt, (l + r) / 2 - tw(txt, 24, R7) / 2, (t + b) / 2 + 8 * s, 24, en ? WHITE : MUTE, R7); c.restore(); if (en) reg(l, t, r, b, id); }
        void editor(android.graphics.Canvas c, float W, float H) { // the whole top screen, live; views are drawn on it with a finger
            float ew = eR - eL, eh = eB - eT, rad = 18 * s; android.graphics.Path.Direction cw = android.graphics.Path.Direction.CW;
            path.reset(); path.setFillType(android.graphics.Path.FillType.EVEN_ODD); path.addRoundRect(eL, eT, eR, eB, rad, rad, cw); // what isn't picked is dimmed
            for (float[] r : vReg) if (r[2] > 0 && r[3] > 0) path.addRect(eL + r[0] * ew, eT + r[1] * eh, eL + (r[0] + r[2]) * ew, eT + (r[1] + r[3]) * eh, cw);
            p.setColor(vReg.isEmpty() ? 0x33000000 : 0x8C000000); c.drawPath(path, p); path.setFillType(android.graphics.Path.FillType.WINDING);
            st.setColor(0xFF2E2E2E); st.setStrokeWidth(2 * s); c.drawRoundRect(eL, eT, eR, eB, rad, rad, st);
            float[][] lay = vPlace(vReg, topW, topH, W, H, 14 * s, 12 * s); // for the zoom each view will get (its own size if it was resized)
            for (int i = 0; i < vReg.size(); i++) { float[] r = vReg.get(i); boolean sel = i == vSel; float l = eL + r[0] * ew, t = eT + r[1] * eh, rg = l + r[2] * ew, bt = t + r[3] * eh;
                st.setColor(sel ? ACC : alpha(WHITE, 0.8f)); st.setStrokeWidth((sel ? 4 : 2.5f) * s); c.drawRect(l, t, rg, bt, st);
                if (rg - l > 44 * s && bt - t > 44 * s) { String nm = String.valueOf(i + 1); p.setColor(sel ? ACC : 0xD0000000); c.drawCircle(l + 22 * s, t + 22 * s, 15 * s, p); tx(c, nm, l + 22 * s - tw(nm, 19, R7) / 2, t + 29 * s, 19, sel ? INK : WHITE, R7); }
                if (i < lay.length && r[2] > 0) { String z = String.format(Locale.US, "%.1fx", (lay[i][2] - lay[i][0]) / (r[2] * topW)); float zw = tw(z, 18, R6) + 18 * s;
                    if (rg - l > zw + 56 * s && bt - t > 48 * s) { rr(c, rg - zw - 8 * s, bt - 36 * s, rg - 8 * s, bt - 8 * s, 14, 0xD0000000, 0); tx(c, z, rg - zw + 1 * s, bt - 15 * s, 18, WHITE, R6); } }
                if (sel) for (int k = 0; k < 4; k++) { float cx = k % 2 == 0 ? l : rg, cy = k < 2 ? t : bt; p.setColor(0x80000000); c.drawCircle(cx, cy, 17 * s, p); p.setColor(WHITE); c.drawCircle(cx, cy, 13 * s, p); p.setColor(ACC); c.drawCircle(cx, cy, 9 * s, p); } }
            float pt = eB + 20 * s, pb = pt + 70 * s, pw = (W - 48 * s - 5 * 10 * s) / 6; // quick picks: corners (minimaps), centre, everything
            for (int i = 0; i < 6; i++) { float l = 24 * s + i * (pw + 10 * s); vBtn(c, l, pt, l + pw, pb, VPRE_N[i], true, 330 + i); }
            String hint = vReg.isEmpty() ? "Drag on the picture to choose a part of the top screen, or pick one above"
                : vSel >= 0 && vSel < vReg.size() ? "View " + (vSel + 1) + ": drag it to move it, drag a corner to resize it"
                : vReg.size() >= 4 ? "4 views is the most: tap one to change it" : "Drag on the picture to add another view, or tap one to change it";
            tx(c, fit(hint, 22, R4, W - 48 * s), 24 * s, pb + 44 * s, 22, DIM, R4);
            float sT = 874 * s, sB = 946 * s, mid = W / 2, bt = 960 * s, bb = H - 30 * s, cy = (bt + bb) / 2 + 11 * s;
            vBtn(c, 24 * s, sT, mid - 6 * s, sB, "Remove view", vSel >= 0 && vSel < vReg.size(), 336);
            vBtn(c, mid + 6 * s, sT, W - 24 * s, sB, "Clear all", !vReg.isEmpty(), 337);
            pushPress(c, 338, 24 * s, bt, mid - 8 * s, bb); rr(c, 24 * s, bt, mid - 8 * s, bb, 22, pressed == 338 ? TONAL_DOWN : TONAL, 0);
            tx(c, "Cancel", (24 * s + mid - 8 * s) / 2 - tw("Cancel", 30, R7) / 2, cy, 30, WHITE, R7); c.restore(); reg(24 * s, bt, mid - 8 * s, bb, 338);
            String dl = vReg.isEmpty() ? "Done: Thor Manager" : "Done";
            pushPress(c, 339, mid + 8 * s, bt, W - 24 * s, bb); rr(c, mid + 8 * s, bt, W - 24 * s, bb, 22, ACC, 0);
            tx(c, dl, (mid + 8 * s + W - 24 * s) / 2 - tw(dl, 30, R7) / 2, cy, 30, INK, R7); c.restore(); reg(mid + 8 * s, bt, W - 24 * s, bb, 339); }
        Object vParent() throws Exception { // Thor Manager's window surface (the mirrors' parent)
            if (vriGet == null) vriGet = View.class.getMethod("getViewRootImpl"); Object vri = vriGet.invoke(this); if (vri == null) return null;
            if (vriSc == null) vriSc = vri.getClass().getMethod("getSurfaceControl"); Object sc = vriSc.invoke(vri); return sc != null && (Boolean) scValid.invoke(sc) ? sc : null; }
        boolean vAny() { for (Object o : vm) if (o != null) return true; return false; }
        void vCheck() { // ~1/s: the window's surface was made again (it hides for a screenshot) or standby came or went -> attach again
            if (!vOn && vMixV <= 0 && !vAny()) return;
            try { scInit(); Object par = vParent(); long pn = par == null ? 0 : scNative.getLong(par); if (pn != vParN || standby != vSb) vDirty = true; } catch (Throwable t) { vDirty = true; }
            if (vDirty) vApply(); }
        void vApply() { // one transaction: mirrors made, moved or dropped to match what's on screen (none in standby)
            try { scInit(); vGeom(getWidth(), getHeight());
                boolean want = (vOn || vMixV > 0) && !standby && !gone; Object par = want ? vParent() : null; long pn = par == null ? 0 : scNative.getLong(par);
                boolean moved = pn != vParN; vParN = pn; vSb = standby;
                Object t = txNew.newInstance(); boolean any = false;
                for (int i = 0; i < 5; i++) {
                    boolean use = par != null && (vEdit ? i == 4 : i < Math.min(vReg.size(), vDst.length));
                    if (!use) { if (vm[i] != null) { txRemove.invoke(t, vm[i]); vOld.add(vm[i]); vm[i] = null; any = true; } continue; }
                    boolean fresh = vm[i] == null; if (fresh && (vm[i] = mirrorTop()) == null) { log("views: the top screen mirror was refused"); continue; }
                    float[] src = i == 4 ? new float[]{0, 0, 1, 1} : vReg.get(i), dst = i == 4 ? new float[]{eL, eT, eR, eB} : vDst[i];
                    int cl = Math.round(src[0] * topW), ct = Math.round(src[1] * topH), cr = Math.round((src[0] + src[2]) * topW), cb = Math.round((src[1] + src[3]) * topH);
                    float k = (dst[2] - dst[0]) / Math.max(1, cr - cl);
                    if (fresh || moved) { txReparent.invoke(t, vm[i], par); txShow.invoke(t, vm[i]); }
                    txLayer.invoke(t, vm[i], i == 4 ? -1 : i - 8); // under Thor Manager's buffer; a later view lies over an earlier one (Move & resize brings the touched one last)
                    txCrop.invoke(t, vm[i], new android.graphics.Rect(cl, ct, cr, cb)); txMatrix.invoke(t, vm[i], k, 0f, 0f, k); txPos.invoke(t, vm[i], dst[0] - k * cl, dst[1] - k * ct); any = true; }
                if (any) txApply.invoke(t);
                for (Object o : vOld) try { scRelease.invoke(o); } catch (Throwable e) { }
            } catch (Throwable e) { log("views: " + (e instanceof InvocationTargetException ? e.getCause() : e)); }
            vOld.clear(); vDirty = false; }
        void vFail(Throwable t) { // a views bug must never take the daemon down (it did: crash loop -> SIGKILL): log it, back to Thor Manager
            java.io.StringWriter w = new java.io.StringWriter(); t.printStackTrace(new java.io.PrintWriter(w)); log("views error, back to Thor Manager: " + w);
            vOn = false; vEdit = false; vArr = false; vMode = 0; vSel = -1; vCtlAt = 0; vDirty = true; kick(); }
        void vDrop() { // Thor Manager going: the mirrors go with it
            if (!vAny()) return;
            try { scInit(); Object t = txNew.newInstance(); for (int i = 0; i < 5; i++) if (vm[i] != null) { txRemove.invoke(t, vm[i]); vOld.add(vm[i]); vm[i] = null; } txApply.invoke(t); for (Object o : vOld) scRelease.invoke(o); } catch (Throwable e) { log("views: " + e); }
            vOld.clear(); vParN = 0; }
    }

    static void topTest() {
        String w = "x\n  Window #1 Window{a u0 g}:\n    mDisplayId=4 rootTaskId=1\n    mOwnerUid=1 package=com.game appop=NONE\n    isVisible=true\n  Window #2 Window{b u0 wall}:\n    mDisplayId=4 rootTaskId=1\n    mOwnerUid=1 package=com.ui appop=NONE\n    isVisible=true\n\n  Hiding System Alert Windows:\n  #0 Window{c u0 s}:\n    mDisplayId=0 rootTaskId=1\n    mOwnerUid=1 package=com.android.settings appop=NONE\n    isVisible=true\n\n  mGlobal";
        if (!drawsBelow(w, "com.game") || drawsBelow(w, "com.android.settings") || drawsBelow(w, "com.none")) throw new AssertionError("bottom screen check");
        if (!ownBlank(BLANK_PKG, BLANK_PKG + ".BlankActivity") || ownBlank(BLANK_PKG, BLANK_PKG + ".MainActivity") || ownBlank("com.game", "x.BlankActivity") || gameLike(BLANK_PKG) || isGame(BLANK_PKG)) throw new AssertionError("Thor Manager as a game");
        long m0 = topMissAt; topMissAt = 0; String[] was = {"com.game", null};
        if (!"com.game".equals(steady(new String[]{null, null}, was, 1000, false)[0]) || !"com.game".equals(steady(new String[]{null, null}, was, 3900, false)[0]) || steady(new String[]{null, null}, was, 4100, false)[0] != null
            || !"b".equals(steady(new String[]{"b", null}, was, 4200, false)[0]) || steady(new String[]{null, null}, was, 5000, true)[0] != null) throw new AssertionError("top app steady"); topMissAt = m0;
        String ga = "org.ppsspp.a", gb = "org.ppsspp.b"; if (!candidates(ga, gb).equals(Collections.singleton(ga)) || !candidates("rip.none.x".equals(ga) ? ga : null, gb).equals(Collections.singleton(gb)) || !candidates(BLANK_PKG, BLANK_PKG).isEmpty() || !candidates(BLANK_PKG, gb).equals(Collections.singleton(gb))) throw new AssertionError("session candidates");
        if (volAuto(true, 0, 8, -1) != -1 || volAuto(true, 5, 8, -1) != 8 || volAuto(true, 5, 0, -1) != 0 || volAuto(true, 5, -1, -1) != -1 || volAuto(false, 0, 8, 5) != -1 || volAuto(false, 8, 8, 5) != 5 || volAuto(false, 0, 0, 5) != 5 || volAuto(false, 3, -1, 5) != -1) throw new AssertionError("silence stays");
        if (volDir(24) != 1 || volDir(25) != -1 || volDir(164) != 101 || volDir(4) != 0) throw new AssertionError("volume keys");
        for (String q : new String[]{"android", "com.android.permissioncontroller", "com.google.android.packageinstaller", "com.android.intentresolver"}) if (!passing(q, null)) throw new AssertionError("passing " + q);
        if (passing("com.android.settings", null) || passing("androidx.app", null) || passing(null, null) || !passing("com.x", "a.SuRequestActivity") || appTop(null) || appTop(BLANK_PKG)) throw new AssertionError("apps page: which app");
        if (!pageFlip(false, 1, 0) || pageFlip(false, 2, 99999) || pageFlip(true, 0, 500) || !pageFlip(true, 0, 5000) || pageFlip(true, 2, 99999)) throw new AssertionError("apps page: flip");
        if (!botWait(true, false, 3000) || botWait(true, true, 3000) || botWait(false, false, 3000) || botWait(true, false, 20000)) throw new AssertionError("bottom picture wait");
        if (!botWrong(983, 4095) || botWrong(4095, 4095) || botWrong(1020, 1025) || botWrong(983, -1)) throw new AssertionError("bottom stuck check");
        int[] k = {reqBri, reqVol, reqSat}; slReq(1, 0); int[] t = slTake(); if (t[1] != 0 || slTake()[1] != -1) throw new AssertionError("slider 0"); reqBri = k[0]; reqVol = k[1]; reqSat = k[2];
        System.out.println("top app, silence ok");
    }
    // ---------------- main loop
    static volatile long lastTick;
    static String[] vis = new String[2];
    static void tick() {
        if (exiting) return;
        long ms = System.currentTimeMillis(), now = System.nanoTime();
        applyHz(ms);
        if (ticks++ % 4 == 0) { loadCfg(); loadLists(); memTune(); }
        inputBoost();
        String[] rc = reqCfg; if (rc != null) { reqCfg = null; userSet(rc[0], rc[1], rc[2]); }
        String rs = reqRestart; if (rs != null) { reqRestart = null; restartGame(rs); }
        for (String[] q; (q = reqQ.poll()) != null; ) try { gset(q[0], q[1], q[2]); } catch (Throwable t) { log("setting " + q[1] + ": " + t); }
        int rqh = reqHz; if (rqh != 0) { reqHz = 0; userHz(rqh); } // after reqQ (fps cap cleared first); not in control(): paused for Game settings = control() skipped, 60/120 taps never applied
        if (reqShot) { reqShot = false; new Thread(ThorGov::screenshot, "shot").start(); }
        int rfn = reqFan; if (rfn != -3) { reqFan = -3; String k = sPkg != null ? sPkg + ".fan" : "fan", nv = rfn < 0 ? "auto" : String.valueOf(rfn);
            if (!nv.equals(user.getProperty(k))) { boolean modeCh = (rfn < 0) != (fanMan() < 0); user.setProperty(k, nv); save(user, D + "/gov_user.prop");
                if (modeCh) { log((sPkg != null ? sPkg : "all") + " fan " + (rfn < 0 ? "automatic" : "manual")); note(rfn < 0 ? "Fan: Automatic" + (sPkg != null ? " (saved for this game)" : "") : "Fan: manual" + (sPkg != null ? " (saved for this game)" : "")); } } }
        int[] rq = slTake();
        for (int i = 0; i < 3; i++) if (rq[i] >= 0) try { slApply(i, rq[i]); slKeep(i, rq[i]); } catch (Throwable t) { log(SLK[i] + " slider: " + t); }
        int rbt = reqBot; if (rbt > 0) { reqBot = -1; user.setProperty(bkey("bbri"), String.valueOf(rbt)); user.setProperty("bbriv", "2"); save(user, D + "/gov_user.prop"); dimPanel(1, BL1); } // bottom slider: applied now, not on the next heat pass
        String[] rf = reqFlt; if (rf != null) { reqFlt = null; String fk = fltKey(rf[0]); user.setProperty(fk + ".flt", rf[1]); save(user, D + "/gov_user.prop"); log(fk + " filter " + rf[1]); osd(appName(rf[0]) + ": " + FL[Arrays.asList(FN).indexOf(rf[1])] + " filter (saved for this game)"); if (rf[0].equals(sPkg)) fltSet(rf[1]); }
        if (ticks % 20 == 11) { if (colourSet && !androidTint()) fltColour(colourNow()); else colourApply(); } // Android rewrites the same matrix: ours again, or ours steps aside
        String[] rh = reqHdr; if (rh != null) { reqHdr = null; user.setProperty(rh[0] + ".hdr", rh[1]); save(user, D + "/gov_user.prop"); log(rh[0] + " hdr " + rh[1]); osd(appName(rh[0]) + ": Adaptive HDR " + HDRUL[Math.max(0, Arrays.asList(HDRU).indexOf(rh[1]))] + " (saved for this game)"); if (rh[0].equals(sPkg)) hdrOn = rh[1]; }
        fltSync(); // Android's colour settings (night light) rewrite the same matrix
        if (System.currentTimeMillis() - keysAt >= 2000 && ci("bottom_keys", 1) == 1) { keysAt = System.currentTimeMillis(); keysGuard(); } // one settings read; at 20 s, closing the app left the top-screen keyboard in use
        if (sPkg != null && !sPkg.equals(apiFor) && ms - sStart > 15000 && ticks % 4 == 2) {
            String a = detectApi(sPkg); apiFor = sPkg;
            if (a != null && !a.equals(learn.getProperty(sPkg + ".api")) && !("Vulkan".equals(a) && "OpenGL ES".equals(learn.getProperty(sPkg + ".api")) && viaAngle(sPkg))) { learn.setProperty(sPkg + ".api", a); save(learn, D + "/gov_learn.prop"); log(sPkg + " renders with " + a); } // ANGLE's Vulkan isn't the game's own API
        }
        if (ddRun() && ticks % 40 == 3) { boolean p0 = ddPin; ddPrefs(); if (p0 != ddPin) { log("DroidDeck GPU hold at max " + (ddPin ? "on: GPU left at the top" : "off: GPU tuned again")); markDirty(); } } // changed in its settings mid-game
        if (sPkg != null && fgFinalAt != sStart && ticks % 8 == 5) { fgNote(sPkg); String v = fgAt.get(sPkg); if (v != null && v.endsWith(":1")) fgFinalAt = sStart; }
        if (sPkg != null && ms - sStart > 8000 && ticks % 20 == 11 && peakFps() >= 10) new File("/data/data/" + sPkg + "/cache/angle_try").delete(); // drew frames on ANGLE = fine (thorfg crash guard; quitting early isn't a failure)
        if (sPkg != null && ms - sStart > 30000 && ticks % 120 == 9) { int pf = peakFps();
            if (!sKey.contains("#fg") && pf >= 10) { learn.setProperty(sKey + ".basefps", String.valueOf(pf)); learn.setProperty(sPkg + ".basefps", String.valueOf(pf)); } // the game's normal fps: frame gen's base before it ever runs
            else if (sKey.contains("#fg") && fgAuto(sKey) && pf > 0) { int m = (int) num(fgRun(sPkg), 1), want = fgHzFor(baseFrom(pf, m, curHz, learnedBase(sPkg)), m);
                if (String.valueOf(want).equals(hzPref(sKey)) || want < num(hzPref(sKey), 0) && learnedBase(sPkg) == 0) { } else { userHz(want); learn.setProperty(sKey + ".fghz", "1"); save(learn, D + "/gov_learn.prop"); log(sKey + " frame generation " + m + "x makes " + pf + " fps: " + want + " Hz to match"); } } // normal fps unknown: never lower (output / n under-reads)
        }
        int limit = tempLimit(); // never above 85 C (user 2026-12-11)
        if (sPkg == null || ticks % 4 == 1 || temp >= limit - 6) { // 12 sensors: once a second, every tick only near the limit (profiled: 13% of the loop)
            cpuT = maxT(cpuZ); gpuT = maxT(gpuZ); int raw = Math.max(cpuT, gpuT);
            temp = prevRaw < 0 ? raw : Math.min(raw, prevRaw); prevRaw = raw; // must hold for two samples before it counts
        }
        boolean slow = sPkg == null || ticks % 4 == 1; // in a session only frames and control run every 250 ms
        boolean screen = slow ? interactive() : lastScreen; lastScreen = screen;
        boolean govOn = on("gov");
        boolean sys = govOn && sysClocks() && !standby && !sysHot; // standby: we take the clocks even from Odin High. DroidDeck/Eden: Odin High mode runs the clocks, no caps/parking/floors from us
        boolean want = govOn && !sys && ownWanted(ms, screen); // only games (+ standby / screen-off sleep) run on our clocks (user 2026-12-18: apps and launcher menus aren't managed)
        if (want && !clocksOwned) takeClocks();
        if (sys && !odinHigh) releaseClocks("2"); // 2 = Odin "High Performance" (1 is "Performance")
        if (!govOn && (clocksOwned || odinHigh)) releaseClocks();
        else if (govOn && !sys && !want && (clocksOwned || odinHigh)) { releaseClocks(); log("no game: clocks back to Android"); }
        sampleUtil();
        fan(ms, screen, limit); scrOn = screen; battTick(ms, screen);
        if (!screen) {
            if (offSince == 0) offSince = ms;
            if (!slept && on("sleep_saver") && ms - offSince > 5000) { sleepEnter(); fan(ms, screen, limit); } // fan off now: the SoC may suspend before the next tick
            endSession("screen off"); lookTick(null, null, false);
            if (govOn) sleepCaps(new File(D + "/lock").exists());
            bottom(vis[0], vis[1], false, ms);
            standbyTick(ms, false);
        } else {
            if (offSince != 0) lastInput = ms; // screen just came on: the screen-off ticks stop while the SoC is suspended, so the time asleep counted as idle and standby showed at once on opening the lid
            offSince = 0;
            if (slept) {
                if (on("lid_guard") && dump(wms).contains("mLidState=LID_CLOSED")) { sh("input keyevent 223"); log("woke with the lid closed: back to sleep"); status(false); return; }
                sleepExit();
            }
            if (slow) { String[] vt = visibleTop(); vis = steady(vt, vis, ms, vt[0] == null && sPkg != null && pidsOf(sPkg).isEmpty()); dropStray(ms); Deck.watch(vis[0], ms); pad(vis[0]); if (kbObs == null) kbWatch(); standbyTick(ms, true); }
            if (ms - odinAt > 5000) { odinAt = ms; odinDashSync(); } // follows the ayn_dash setting
            if (slow && (new File("/dev/tt_trim").delete() || sPkg == null && !dashOn && !standby && ms - trimAt > 300000)) trimMem(true); // `touch /dev/tt_trim` = trim now (logs PSS)
            if (slow && sPkg != null) { String tf = read("/dev/tt_flt"); if (tf != null && new File("/dev/tt_flt").delete()) reqFlt = new String[]{sPkg, tf.trim()}; } // `echo crt > /dev/tt_flt` = set this game's filter (tests)
            if (slow && new File("/dev/tt_banner").exists()) { String[] g = String.valueOf(read("/dev/tt_banner")).trim().split("\\|"); new File("/dev/tt_banner").delete(); banner(g[0], g.length > 1 ? g[1] : "", g.length > 2 ? (int) num(g[2], 0) : 0); } // `echo "Title|text|0-2" > /dev/tt_banner` = show a banner (tests, scripts)
            if (slow && new File("/dev/tt_shot").exists()) { String v = String.valueOf(read("/dev/tt_shot")).trim(); new File("/dev/tt_shot").delete(); Dash d = dash; // `touch /dev/tt_shot` = Screenshot (tests); `echo fly >` = as if the Screenshot button was pressed
                if ("fly".equals(v) && d != null) { System.arraycopy(d.btn5, 0, flyFrom, 0, 4); shotFly = true; } new Thread(ThorGov::screenshot, "shot").start(); }
            if (slow && new File("/dev/tt_tap").exists()) { String v = String.valueOf(read("/dev/tt_tap")).trim(); new File("/dev/tt_tap").delete(); Dash d = dash; // tests: `echo 261 > /dev/tt_tap` = a Thor Manager tap on id 261, `x` = the gallery viewer's X
                if ("x".equals(v)) { Runnable r = galTopX; if (r != null) ui.post(r); } else if (d != null) { int id = (int) num(v, -1); if (id >= 0) ui.post(() -> { d.touchAt = System.currentTimeMillis(); d.press(id); }); } }
            if (slow && new File("/dev/tt_gset").exists()) { String[] g = String.valueOf(read("/dev/tt_gset")).trim().split("\\s+"); new File("/dev/tt_gset").delete(); if (g.length == 3) reqQ.add(g); } // `echo "pkg key value" > /dev/tt_gset` = a Thor Manager setting tap (tests, scripts)
            if (slow && new File("/dev/tt_hzlock").exists()) { float r = (float) num(String.valueOf(read("/dev/tt_hzlock")).trim(), 0); new File("/dev/tt_hzlock").delete(); hzLock(r); } // tests: `echo 120 > /dev/tt_hzlock`, 0 = off
            if (slow && new File("/dev/tt_pause").delete()) requestPause(!wantPause, "tt_pause"); // `touch /dev/tt_pause` = Pause/Resume (mappable)
            if (slow && new File("/dev/tt_dashtab").exists()) { String v = String.valueOf(read("/dev/tt_dashtab")).trim(); new File("/dev/tt_dashtab").delete(); Dash d = dash; // `echo "1 3" > /dev/tt_dashtab` = Thor Manager page (tab, sub): screenshots/tests (injected taps don't reach it)
                if (d != null) { String[] a = v.split(" "); d.tab = (int) num(a[0], 0); if (a.length > 1) d.sub = (int) num(a[1], 0); d.touchAt = System.currentTimeMillis(); d.kick(); } } // touchAt: like a real tap, or the page's slide waits for the 1 s redraw
            if (slow && new File("/dev/tt_views").exists()) { String v = String.valueOf(read("/dev/tt_views")).trim(); new File("/dev/tt_views").delete(); Dash d = dash; if (d != null) ui.post(() -> d.vCmd(v)); } // tests: `echo on|off|edit|done|cancel|ctl > /dev/tt_views`, `echo "set x,y,w,h;..." >` = Top screen views
            if (slow && new File("/dev/tt_deck").exists()) { String v = String.valueOf(read("/dev/tt_deck")).trim(); new File("/dev/tt_deck").delete(); ui.post(() -> Deck.cmd(v)); }
            if (slow) { demo = new File("/dev/tt_demo").exists(); demoApps = demo ? String.valueOf(read("/dev/tt_demo")) : ""; }
            if (slow && new File("/dev/tt_dash").delete()) new Thread(() -> toggleDash(null)).start(); // `touch /dev/tt_dash` = the AYN button's Thor Manager toggle
            String top = vis[0], bot = vis[1];
            if (govOn) boostTick(ms, top, limit);
            if (govOn && boosting() && !clocksOwned && !odinHigh) { ownAt = ms; takeClocks(); } // a launch: full clocks now, not a tick later
            if (sPkg != null && !(sPkg.equals(top) || sPkg.equals(bot))) endSession("left");
            if (slow && sPkg != null && !sPkg.equals(top) && !wantPause && !paused && candidates(top, null).size() > 0) endSession("another game on the top screen");
            if (slow) lookTick(top, bot, true);
            if (slow) { warnTick(ms, limit); if (top != null && !top.equals(banTop)) { boolean first = banTop == null; banTop = top; if (!first && sPkg == null && !isHome(top) && !hands.contains(top) && ms - bootAt > 180000 && gameLike(top) && !top.equals(appliedPkg)) loadBanner(top); else if (isHome(top)) appliedPkg = null; } }
            if (slow && sPkg != null && sPkg.equals(top) && !wantPause && !sKey.equals(keyOf(sPkg))) endSession("game changed");
            if (slow && sPkg != null && !wantPause && !paused && EMU.matcher(sPkg).find() && onMenu(sPkg)) endSession("back in its menus"); // its game list is an app // not while paused: ending resumed the game under Game settings // another game in the same emulator
            if (sPkg == null) {
                if (govOn) for (Dom d : doms) { int c = standby && ms >= sbReadyAt ? 0 : d.top, k = standby && ms >= sbReadyAt ? d.maxPark : 0; if (d.cap != c || d.park != k) { d.cap = c; d.park = k; markDirty(); } } // standby: lowest clocks
                Set<String> cand = candidates(top, bot);
                String best = null; int bf = -1;
                if (!cand.isEmpty()) for (String l : layersOf(cand)) { int f = window(presents(l), now, 60)[0]; if (f > bf) { bf = f; best = l; } }
                if (best != null && (bf >= 20 || held(keyOf(pkgOf(best)), pkgOf(best)))) { if (++lowFpsTicks >= 3) { lowFpsTicks = 0; startSession(pkgOf(best), best); } }
                else lowFpsTicks = 0;
                boolean launching = top != null && !isHome(top) && !hands.contains(top) && gameLike(top); // a game opening: its Hz (and Thor Manager's "your setting") right away, not after the session starts
                if (launching) { String hm = hzSrc(keyOf(top), top); hzMode = "default".equals(hm) ? "auto" : hm; if ("auto".equals(hzMode) && appHz(top)) hzMode = "app"; } else hzMode = "base";
                if (sPkg == null && on("gov_hz") && curHz != idleHz(top) && hzRestoreAt == 0) hzRestoreAt = ms + (launching ? 0 : 2000);
                if (hzRestoreAt > 0 && ms >= hzRestoreAt) { if (sPkg == null) setHz(idleHz(top)); hzRestoreAt = 0; }
            } else {
                hzRestoreAt = 0;
                if (standby && govOn && ms >= sbReadyAt) standbyCaps(); else if (!standby) { if (sbCaps != null) standbyRestore(); if (boosting() && govOn && !sysClocks()) boostCaps(); else if (!paused) { if (afterStall(System.nanoTime() / 1000000, lastTick)) { govQuietUntil = ms + 5000; log("the loop stood still for " + (System.nanoTime() / 1000000 - lastTick) / 1000 + " s: clocks kept"); } control(now); if (govOn && sPkg != null && sPkg.equals(top) && !wantPause && !sysClocks() && !perfMax && on("launch_boost") && ms - sStart > 10000) { loadTick(ms, limit); if (boosting()) boostCaps(); } } } // paused: clocks stay put; loading: full CPU clocks
                if (sampledAt != now) sample(now);
                recTick(ms);
                if (fps < 5 && slow) { String bl = null; int bf2 = 19; for (String l : layersOf(Collections.singleton(sPkg))) { int f = window(presents(l), now, 60)[0]; if (f > bf2) { bf2 = f; bl = l; } } if (bl != null && !bl.equals(sLayer)) { log(sPkg + " frames now in " + bl); sLayer = bl; } } // e.g. menu -> game layer
                if (fps < 5) { if (held(sKey, sPkg) || paused || standby || still(ms) && sPkg.equals(top)) lowFpsTicks = 0; else if (++lowFpsTicks >= 16) { lowFpsTicks = 0; endSession("stopped rendering"); } } else lowFpsTicks = 0;
            }
            if (slow) bottom(top, bot, true, ms);
            if (slow) { dimGuard(); bgAudioGuard(ms); }
            if (sPkg != null && on("game_prio") && !"0".equals(user.getProperty(sPkg + ".mem"))) prio(true, ms); else if (!demoted.isEmpty()) prio(false, ms);
        }
        thermalGuard(ms, limit); topDim(ms, screen, limit); recIdle(ms);
        { double pw = powerNow(); tdpStep(ms, pw);
          if (pw == 0) { if (++pwrZero == 120) log("power: on battery but the battery sensor reads 0 A for 30 s: no power reading, the power limit can't act"); } else pwrZero = 0; if (sPkg != null && pw > 0 && !paused) { sessWh += pw * 0.25 / 3600; sessDis += 0.25; } }
        if (ticks % 4 == 3) { xhairSync(); gyroSync(); }
        if (ms - dndAt > 300000) { dndAt = ms; new Thread(ThorGov::dndOn, "dnd").start(); }
        if (clocksOwned) applyCaps(false);
        if (slow) status(screen);
    }
    static long hzRestoreAt; static volatile boolean lastScreen = true;
    // Android calls this when the app on screen changes: the loop looks at once (it waited up to 1 s outside games, so an app's first second
    // loaded at normal clocks). At most every 200 ms, never with the screen off or in a session (that loop runs every 250 ms anyway)
    static final Object ctlWake = new Object(); static boolean ctlWoken; static long wokenAt; static Object taskL;
    static void watchTasks() {
        try {
            taskL = new android.app.TaskStackListener() { @Override public void onTaskStackChanged() { long t = System.currentTimeMillis();
                synchronized (ctlWake) { if (sPkg != null || !lastScreen || t - wokenAt < 200 && t >= wokenAt) return; wokenAt = t; ctlWoken = true; ctlWake.notify(); } } };
            Object a = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            for (Method m : a.getClass().getMethods()) if (m.getName().equals("registerTaskStackListener")) { m.invoke(a, taskL); log("app switches watched"); return; }
        } catch (Throwable t) { log("app switches not watched, looking once a second: " + (t.getCause() != null ? t.getCause() : t)); }
    }
    // ---------------- v5.6 battery analyser: sleep reports ($D/sleep.tsv: off on pct0 pct1 charged apps) and apps burning CPU in the
    // background ($D/drain.tsv: time pkg cpu_s window_s). Per-uid CPU time comes from /proc/uid_cputime (one read per 10 min / per sleep).
    // An app using >= 20% of a core in the background for 10 min, or most of the CPU during a sleep that drained > 2%/h, gets a banner.
    static boolean btScr = true; static long btOffAt, btWinAt; static int btOffPct; static boolean btOffChg; static Map<Integer, Long> btOffCpu, btWinCpu;
    static final Set<String> btFg = new HashSet<>(); // every app on screen during the current 10 min window: its CPU then was foreground use, not background drain
    static final Map<String, Long> drainWarned = new HashMap<>();
    static Map<Integer, Long> uidCpu() { Map<Integer, Long> m = new HashMap<>(); String s = readSys("/proc/uid_cputime/show_uid_stat"); if (s == null) return m;
        for (String l : s.split("\n")) { int c = l.indexOf(':'); if (c <= 0) continue; String[] p = l.substring(c + 1).trim().split("\\s+"); if (p.length < 2) continue;
            try { int u = Integer.parseInt(l.substring(0, c).trim()); if (u % 100000 >= 10000) m.put(u, (Long.parseLong(p[0]) + Long.parseLong(p[1])) / 1000); } catch (Exception e) { } }
        return m; }
    static Object pmgr() throws Exception { return ctx.getClass().getMethod("getPackageManager").invoke(ctx); }
    static String pkgOfUid(int u) { try { Object pm = pmgr(); String[] p = (String[]) pm.getClass().getMethod("getPackagesForUid", int.class).invoke(pm, u); if (p != null && p.length > 0) { Arrays.sort(p); return p[0]; } } catch (Throwable t) { } return null; }
    static int uidOfPkg(String p) { try { if (p == null) return -1; Object pm = pmgr(), ai = pm.getClass().getMethod("getApplicationInfo", String.class, int.class).invoke(pm, p, 0); return ai.getClass().getField("uid").getInt(ai); } catch (Throwable t) { return -1; } }
    // [uid, cpu ms] by CPU used between two snapshots, most first
    static List<long[]> cpuTop(Map<Integer, Long> a, Map<Integer, Long> b, Set<Integer> skip) { List<long[]> l = new ArrayList<>(); if (a == null || b == null) return l;
        for (Map.Entry<Integer, Long> e : b.entrySet()) { Long o = a.get(e.getKey()); long d = e.getValue() - (o == null ? 0 : o); if (d > 0 && (skip == null || !skip.contains(e.getKey()))) l.add(new long[]{e.getKey(), d}); }
        l.sort((x, y) -> Long.compare(y[1], x[1])); return l; }
    static boolean battCharging() { String st = String.valueOf(read(BAT + "status")).trim(); return st.equals("Charging") || st.equals("Full"); }
    static void appendTsv(String f, String line, int keep) { try { File fl = new File(D + "/" + f); try (FileWriter w = new FileWriter(fl, true)) { w.write(line + "\n"); }
        if (fl.length() > keep * 160L) { List<String> ls = lines(fl.getPath()); if (ls.size() > keep) try (FileWriter w = new FileWriter(fl)) { for (String x : ls.subList(ls.size() - keep, ls.size())) w.write(x + "\n"); } } } catch (Exception e) { } }
    static void drainWarn(String pkg, String text) { if (pkg == null || pkg.equals("dev.claude.thortuner")) return; long n = System.currentTimeMillis(); Long t = drainWarned.get(pkg); if (t != null && n - t < 6 * 3600000L) return;
        drainWarned.put(pkg, n); banner(nameOf(pkg) + " is draining battery", text, 2, "battery"); }
    static void battTick(long ms, boolean screen) {
        if (ctx == null || testing) return;
        if (!screen && btScr) { btScr = false; btOffAt = System.currentTimeMillis(); btOffPct = (int) num(read(BAT + "capacity"), -1); btOffChg = battCharging(); btOffCpu = uidCpu(); btWinAt = 0; return; }
        if (screen && !btScr) { btScr = true; long now = System.currentTimeMillis(), dur = now - btOffAt; btWinAt = 0;
            if (btOffAt > 0 && dur > 600000 && btOffPct >= 0) { int p1 = (int) num(read(BAT + "capacity"), -1); boolean chg = btOffChg || battCharging(); List<long[]> top = cpuTop(btOffCpu, uidCpu(), null);
                StringBuilder ap = new StringBuilder(); for (int i = 0; i < Math.min(3, top.size()); i++) { String p = pkgOfUid((int) top.get(i)[0]); if (p != null) ap.append(ap.length() > 0 ? "," : "").append(p).append(':').append(top.get(i)[1] / 1000); }
                appendTsv("sleep.tsv", (btOffAt / 1000) + "\t" + (now / 1000) + "\t" + btOffPct + "\t" + p1 + "\t" + (chg ? 1 : 0) + "\t" + ap, 60);
                double rate = (btOffPct - p1) / (dur / 3.6e6); log(String.format(Locale.US, "sleep report: %.1f h, %d%% -> %d%%%s, busiest %s", dur / 3.6e6, btOffPct, p1, chg ? " (charged)" : String.format(Locale.US, " (%.1f%%/h)", rate), ap.length() > 0 ? ap : "-"));
                if (!chg && dur > 3600000 && rate > 2 && !top.isEmpty() && top.get(0)[1] > 300000) { String p = pkgOfUid((int) top.get(0)[0]);
                    drainWarn(p, String.format(Locale.US, "Busy for %d min while the Thor slept (%.1f%% an hour)", top.get(0)[1] / 60000, rate)); } }
            return; }
        if (!screen) return;
        if (btWinAt == 0 || ms < btWinAt) { btWinAt = ms; btWinCpu = uidCpu(); btFg.clear(); }
        for (String p : new String[]{vis[0], vis[1], sPkg, lookPkg}) if (p != null) btFg.add(p); // seen on screen at any point of the window (was: only at its end, so a game closed mid-window read as background drain)
        if (ms - btWinAt < 600000) return;
        Map<Integer, Long> now = uidCpu(); long win = ms - btWinAt; Set<Integer> skip = new HashSet<>();
        for (String p : btFg) { int u = uidOfPkg(p); if (u > 0) skip.add(u); } btFg.clear(); // what was on screen may use the CPU
        List<long[]> top = cpuTop(btWinCpu, now, skip); btWinAt = ms; btWinCpu = now;
        for (long[] t : top) { if (t[1] < win / 5) break; String p = pkgOfUid((int) t[0]); if (p == null || isHome(p)) continue;
            appendTsv("drain.tsv", (System.currentTimeMillis() / 1000) + "\t" + p + "\t" + (t[1] / 1000) + "\t" + (win / 1000), 400);
            if (!battCharging()) drainWarn(p, String.format(Locale.US, "Running in the background: %d%% of a CPU core for %d min", t[1] * 100 / win, win / 60000)); }
    }
    // open a Thor Tuner app page (banner tap): the page is read by the app at start / resume (tt.sh openpage)
    static void openApp(String page) { new Thread(() -> { try (FileWriter w = new FileWriter(D + "/open_page")) { w.write(page); } catch (Exception e) { } sh("am start -n dev.claude.thortuner/.MainActivity >/dev/null 2>&1"); }).start(); }
    // ---------------- sleep saver: what the Automate "Standby Battery Saver" flow and SleepManager did, 5 s after screen off.
    // Only what we switched off is switched back on (kept in gov.state, so a daemon restart mid-sleep still restores).
    static long offSince; static boolean slept;
    static void sleepEnter() {
        Thread w = wakeT; if (w != null) try { w.join(15000); } catch (InterruptedException e) { } // the last wake may still be turning radios on: reading wifi_on mid-restore recorded the wrong state
        trimMem(false);
        // each step is recorded in gov.state BEFORE it is done: a daemon killed mid-way still restores it (restoring a value that
        // never changed is harmless; a change that was never recorded is lost for good). Only what was on is recorded.
        state.setProperty("slept", ""); save(state, D + "/gov.state"); slept = true;
        if (wifiOn(getGlob("wifi_on"))) { sleptTok("wifi"); sh("cmd wifi set-wifi-enabled disabled"); }
        if (wifiOn(getGlob("bluetooth_on"))) { sleptTok("bt"); sh("cmd bluetooth_manager disable"); }
        if ("0".equals(getGlob("airplane_mode_on"))) { sleptTok("airplane"); sh("cmd connectivity airplane-mode enable"); } // after wifi/bt off: leaving airplane restores them off, then we turn them on
        if (Boolean.FALSE.equals(sensorsOff())) { sleptTok("sensors"); sh("service call sensor_privacy 9 i32 1"); } // already off (the user's own toggle, or standby's): not ours to turn back on
        if (saverWanted()) { sleptTok("saver"); saverSet(true, null); }
        sleptTok("idle"); sh("dumpsys deviceidle force-idle");
        // the game on screen when the lid closed: frozen whole (cgroup v2 freezer, what Android does to cached apps), so it
        // uses no CPU and its audio/wakelocks stop keeping the SoC out of suspend; thawed first thing on wake, same pid, same state
        // Before freezing: background-restrict it, so Android holds its jobs/alarms instead of starting a service in a frozen
        // process (no answer in 200 s = ANR = killed). 1.5 s lets services it stops for the restriction finish first.
        if (on("sleep_freeze")) {
            List<String> fz = new ArrayList<>();
            for (String p : vis) { int u = uidOf(p); if (u >= 10000 && !isHome(p) && !fz.contains(p)) fz.add(p); }
            for (String p : fz) { String m = sh("cmd appops get " + p + " RUN_ANY_IN_BACKGROUND");
                if (!m.contains(": ignore")) { sleptTok("rb" + p + "=" + (m.contains(": allow") ? "allow" : "default")); sh("cmd appops set " + p + " RUN_ANY_IN_BACKGROUND ignore"); } }
            if (!fz.isEmpty()) try { Thread.sleep(1500); } catch (InterruptedException e) { }
            for (String p : fz) { int u = uidOf(p); if (u >= 10000 && !(" " + state.getProperty("slept", "")).contains(" fz" + u + " ")) { sleptTok("fz" + u); if (!write(CG + u + "/cgroup.freeze", 1)) log("sleep: could not freeze " + p + " (" + CG + u + ")"); } }
        }
        log("sleep: off " + state.getProperty("slept", ""));
    }
    static final String CG = "/sys/fs/cgroup/uid_";
    static volatile Thread wakeT;
    static final Object stLock = new Object(); // gov.state token lists: never the class lock (readSys on the UI thread waits on that)
    static void sleptTok(String t) { synchronized (stLock) { state.setProperty("slept", state.getProperty("slept", "") + t + " "); save(state, D + "/gov.state"); } }
    // Android's stored radio states: wifi_on 1 = on, 2 = on in airplane mode, 0 = off, 3 = off in airplane mode (it was on before
    // airplane mode); bluetooth_on 1 = on, 2 = on in airplane mode. "not 0" counted 3 as on, so a wake turned Wi-Fi on in airplane mode
    static boolean wifiOn(String v) { return "1".equals(v) || "2".equals(v); }
    // Battery Saver on/off for standby and sleep, with a marker file outside gov.state: Android restores Battery Saver after a reboot
    // (low_power_sticky), so tt.sh boot turns ours off if the Thor went down while it was on (v5.6 bug: saver left on at boot)
    static void saverSet(boolean on, String other) { File f = new File(testing ? "/data/local/tmp/saver.ours.test" : D + "/saver.ours"); if (on) { try { new FileOutputStream(f).close(); } catch (Exception e) { } } sh("cmd power set-mode " + (on ? 1 : 0)); if (!on && !state.getProperty(other, "").contains("saver")) f.delete(); } // other = the other record (standby / sleep) that may still hold it
    static boolean saverWanted() { String st = String.valueOf(read("/sys/class/power_supply/battery/status")).trim(); return !st.equals("Charging") && !st.equals("Full") && "0".equals(getGlob("low_power")); }
    // sensor privacy (ISensorPrivacyManager 6 = isSensorPrivacyEnabled, 9 = setSensorPrivacy on Android 13): TRUE = sensors are off,
    // null = unreadable (other Android version / service): then we leave sensors alone rather than flip a state we can't restore
    static Boolean sensorsOff() { return parcelBool(sh("service call sensor_privacy 6")); }
    static Boolean parcelBool(String r) { Matcher m = Pattern.compile("Parcel\\(\\s*([0-9a-f]{8})\\s+([0-9a-f]{8})").matcher(r == null ? "" : r); if (!m.find() || !m.group(1).equals("00000000")) return null; return !m.group(2).equals("00000000"); }
    static int uidOf(String p) { return p == null || !p.matches("[\\w.]+") ? -1 : (int) num(String.valueOf(sh("stat -c %u /data/data/" + p)), -1); } // a fork, once per sleep
    static void thaw(String did) {
        for (String t : did.split(" ")) if (t.startsWith("fz")) write(CG + t.substring(2) + "/cgroup.freeze", 0);
        for (String t : did.split(" ")) if (t.startsWith("rb") && t.indexOf('=') > 2) sh("cmd appops set " + t.substring(2, t.indexOf('=')) + " RUN_ANY_IN_BACKGROUND " + t.substring(t.indexOf('=') + 1)); // the user's own setting back
    }
    static void sleepExit() {
        slept = false;
        String did = state.getProperty("slept", ""); thaw(did);
        // the record stays until everything is back on: removed first, a daemon killed during the seconds of radio calls below
        // left Wi-Fi/BT off and airplane mode on for good (the restarted daemon redoes the whole restore from the record)
        Thread t = new Thread(() -> { // radios take a while: never hold the control loop
            // panels first: Wi-Fi's PCIe link coming up during the bottom panel's power-on (~1.6 s) matched its DSI commands
            // failing after a long sleep (bottom panel dark until reboot, 2026-12-13)
            if (!testing) try { Thread.sleep(3000); } catch (InterruptedException e) { }
            if (did.contains("sensors")) sh("service call sensor_privacy 9 i32 0");
            if (did.contains("idle")) sh("dumpsys deviceidle unforce");
            if (did.contains("saver")) saverSet(false, "sb");
            if (did.contains("airplane")) sh("cmd connectivity airplane-mode disable");
            if (did.contains("wifi")) sh("cmd wifi set-wifi-enabled enabled");
            if (did.contains("bt")) sh("cmd bluetooth_manager enable");
            log("wake: back on " + did);
            synchronized (stLock) { if (!slept) { state.remove("slept"); save(state, D + "/gov.state"); } } // a new sleep (lid closed again) owns the record now
            if (testing) return;
            try { Thread.sleep(3000); } catch (InterruptedException e) { }
            log("wake: panels top " + read(BL0) + " bottom " + read(BL) + (dash != null ? " (Thor Manager)" : "") + (blankFor != null ? " (black for " + blankFor + ")" : "")); // diagnoses a bottom screen that stays off after the lid opens
        }, "wake"); wakeT = t; t.start();
    }
    // fan rpm from our own duty (measured 4000 = 2100 rpm, 50000 = 12300). The tach file is never read: its driver enables
    // the tach IRQ, busy-waits 100 ms and disables it, so two readers at once (us + Odin's pservice) unbalance the IRQ and
    // it reads 0 until reboot ("Unbalanced enable for IRQ 304"). -1 = Odin drives the fan.
    static long rpm() { return !fanOwned ? -1 : fanDuty <= 0 ? 0 : Math.round(2100 + (fanDuty - 4000) * 10200 / 46000.0); }
    static void status(boolean screen) {
        long rpm = rpm();
        StringBuilder b = new StringBuilder("{");
        b.append("\"on\":").append(on("gov") ? 1 : 0).append(",\"screen\":").append(screen ? 1 : 0)
         .append(",\"pkg\":\"").append(sPkg == null ? "" : sPkg).append("\",\"fps\":").append(sPkg == null ? 0 : fps)
         .append(",\"target\":").append(sPkg == null ? 0 : target).append(",\"hz\":").append(sPkg != null && panelHz > 0 ? panelHz : curHz).append(",\"hzm\":\"").append(hzMode)
         .append("\",\"t\":").append(temp).append(",\"rpm\":").append(rpm)
         .append(",\"duty\":").append(fanOwned ? Math.round(fanDuty * 100 / FAN_MAX) : -1).append(",\"bottom\":\"").append(bottomState).append("\",\"caps\":[");
        for (int i = 0; i < doms.size(); i++) b.append(i > 0 ? "," : "").append(doms.get(i).mhz());
        b.append("],\"kcap\":["); // the cap the kernel enforces now (lower = a kernel thermal limit; higher = ours not in force, see kerr)
        for (int i = 0; i < doms.size(); i++) b.append(i > 0 ? "," : "").append(kcapMhz(doms.get(i)));
        b.append("],\"kerr\":[");
        for (int i = 0; i < doms.size(); i++) b.append(i > 0 ? "," : "").append(clocksOwned && doms.get(i).refused() ? 1 : 0);
        b.append("],\"tops\":[");
        for (int i = 0; i < doms.size(); i++) b.append(i > 0 ? "," : "").append(doms.get(i).f[doms.get(i).top] / (doms.get(i).gpu ? 1000000 : 1000));
        b.append("],\"park\":[");
        for (int i = 0; i < doms.size(); i++) b.append(i > 0 ? "," : "").append(doms.get(i).parkEff());
        b.append("],\"util\":[");
        for (int i = 0; i < doms.size(); i++) b.append(i > 0 ? "," : "").append(Math.round(doms.get(i).util * 100));
        b.append("],\"cur\":["); // live clocks, for Thor Tuner's graphs
        for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); b.append(i > 0 ? "," : "").append(d.gpu ? num(read(KGSL + "gpuclk"), 0) / 1000000 : num(read(CPUF + d.cpus[0] + "/scaling_cur_freq"), 0) / 1000); }
        String bat = "/sys/class/power_supply/battery/";
        b.append("],\"w\":").append(Math.round(Math.abs(num(read(bat + "current_now"), 0) * (double) num(read(bat + "voltage_now"), 0)) / 1e11) / 10.0)
         .append(",\"lim\":").append(tLimit).append(",\"jank\":").append(sPkg == null ? 0 : jank).append(",\"still\":").append(sPkg != null && still(System.currentTimeMillis()))
         .append(",\"state\":\"").append(learning().replace("\"", "'")).append("\"");
        long[] mem = memInfo(); String cs = read(bat + "status");
        b.append(",\"ram\":").append(mem[1] / 1024).append(",\"ramt\":").append(mem[0] / 1024).append(",\"grss\":").append(gameRss / 1024)
         .append(",\"psi\":").append(psi).append(",\"ddr\":").append(num(read("/sys/devices/system/cpu/bus_dcvs/DDR/cur_freq"), 0) / 1000).append(",\"ddrf\":").append(DDR_F[ddrLvl] / 1000).append(",\"led\":\"").append(ledShown()).append("\"")
         .append(",\"held\":").append(demoted.size()).append(",\"dim\":").append(Math.round(heatDim * 100)).append(",\"swap\":").append(num(read(SWAP), 0))
         .append(",\"chg\":").append(cs != null && cs.startsWith("Charging") ? 1 : 0);
        b.append(",\"bound\":\"").append(sPkg == null ? "" : boundStr).append("\",\"ts\":").append(System.currentTimeMillis() / 1000).append("}");
        write("/dev/tt_gov.json.tmp", b); new File("/dev/tt_gov.json.tmp").renameTo(new File("/dev/tt_gov.json")); // tmpfs: no flash writes every tick
    }

    static void init() throws Exception {
        sf = svc("SurfaceFlinger"); wms = svc("window"); power = svc("power");
        initDoms(); findZones();
        state = props(D + "/gov.state");
        backlight(false); // died while Thor Manager was dimmed: bottom screen back to its brightness
        // mem_tune (memTune): MGLRU reclaim and no zram swap read-ahead (page-cluster 0); off = the kernel's own values, saved before the first change
        slRecover();
        { String sb = state.getProperty("swap"); if (sb != null) { write(SWAP, sb); state.remove("swap"); save(state, D + "/gov.state"); } } // died mid-game: stock swappiness
        for (String x : state.getProperty("demoted", "").split(",")) { int c = x.indexOf(':'); if (c > 0) demoted.put((int) num(x.substring(0, c), 0), x.substring(c + 1)); }
        if (!demoted.isEmpty()) prio(false, 0); // died mid-game: moved apps back to their groups
        if (state.getProperty("paused") != null) { sh("kill -CONT " + state.getProperty("paused")); log("thawed a game left paused: " + state.getProperty("paused")); state.remove("paused"); save(state, D + "/gov.state"); }
        write(BLK_BG, "no-change");
        if (state.getProperty("pad") != null) { padWrite((int) num(state.getProperty("pad"), 1)); state.remove("pad"); save(state, D + "/gov.state"); } // died mid-game: the user's own button layout back
        write("/dev/cpuctl/background/cpu.shares", 1024); write("/dev/cpuctl/top-app/cpu.uclamp.latency_sensitive", 0); // died mid-game: stock weights (apps it moved go back on their next state change)
        for (String[] k : new String[][]{{"bl0", BL0}, {"blh1", BL1}}) { String b = state.getProperty(k[0]); if (b != null) { write(k[1], num(b, 2047)); state.remove(k[0]); save(state, D + "/gov.state"); } } // died while heat-dimmed
        if (state.remove("flt") != null) { if (!androidTint()) fltColour(null); save(state, D + "/gov.state"); } // died with a filter on: colours back to normal
        if (state.remove("sb_mute") != null) state.setProperty("sb", state.getProperty("sb", "") + " mute"); // old builds' key
        sbPower(false); // died during standby
        { String b = state.getProperty("led"); if (b != null) { putSys(LED, b); state.remove("led"); save(state, D + "/gov.state"); } }
        // stock core_ctl min_cpus, kept across daemon restarts (a restart while parked would read our own lowered value)
        for (Dom d : doms) if (d.cc != null) { String k = "ccmin_" + d.name; if (state.getProperty(k) == null) { state.setProperty(k, String.valueOf(d.ccMin0)); save(state, D + "/gov.state"); } d.ccMin0 = (int) num(state.getProperty(k), d.ccMin0); }
        if (state.getProperty("base_hz") == null) { state.setProperty("base_hz", String.valueOf(readHz())); save(state, D + "/gov.state"); }
        baseHz = (int) num(state.getProperty("base_hz", "120"), 120); if (baseHz != 60 && baseHz != 120) baseHz = 120; // a damaged gov.state must not stop the daemon
        curHz = hzSet = readHz();
        slept = state.getProperty("slept") != null; // restored at the next screen on
        if (slept && ctx != null && interactive()) { log("start: screen already on, sleep record restored now"); sleepExit(); } // after a reboot no screen-on event comes: the record (Battery Saver, radios) sat until the next sleep/wake (v5.6 bug)
        loadCfg(); loadLists();
    }

    // sleep saver restore against a simulated Android (Settings.Global radios, sensor privacy, Battery Saver): every starting state comes
    // back exactly after sleep + wake, repeated cycles, and a daemon killed after any single step (state = what gov.state held)
    static void restoreTest() {
        if (!Boolean.TRUE.equals(parcelBool("Result: Parcel(00000000 00000001   '........')")) || !Boolean.FALSE.equals(parcelBool("Result: Parcel(00000000 00000000   '........')"))
            || parcelBool("Result: Parcel(fffffffc ffffffb6 'Not a data message')") != null || parcelBool("service not found") != null) throw new AssertionError("parcel bool");
        if (wifiOn("3") || wifiOn("0") || !wifiOn("2") || !wifiOn("1")) throw new AssertionError("wifi states");
        { String cp0 = System.getProperty("java.class.path"); File td = new File("classes/ttmod"); td.mkdirs(); // module dir from the class path (a no-Magisk install)
          try { new File(td, "tt.sh").createNewFile(); System.setProperty("java.class.path", "classes/ttmod/thorgov.dex"); if (!modDir("x").equals("classes/ttmod")) throw new AssertionError("module dir " + modDir("x"));
            System.setProperty("java.class.path", "/nowhere/thorgov.dex"); if (!modDir("x").equals("x")) throw new AssertionError("module dir fallback");
          } catch (IOException e) { } finally { System.setProperty("java.class.path", cp0); new File(td, "tt.sh").delete(); td.delete(); } }
        Map<String, String> sys = new HashMap<>(); int[] crashAt = {-1}, n = {0};
        shHook = c -> { String r = sim(sys, c); if (crashAt[0] >= 0 && n[0]++ == crashAt[0]) throw new IllegalStateException("killed"); return r; }; // killed right after the step took effect
        sleepCycles(sys, crashAt, n);
    }
    // the shell commands the sleep saver uses, on a model of Android's stored states (WifiSettingsStore / BluetoothManagerService values)
    static String sim(Map<String, String> sys, String c) {
        boolean apm = "1".equals(sys.get("airplane_mode_on"));
            if (c.startsWith("settings get global ")) return sys.getOrDefault(c.substring(20).trim(), "null");
            if (c.equals("cmd wifi set-wifi-enabled disabled")) sys.put("wifi_on", "0");
            else if (c.equals("cmd wifi set-wifi-enabled enabled")) sys.put("wifi_on", apm ? "2" : "1");
            else if (c.equals("cmd bluetooth_manager disable")) sys.put("bluetooth_on", "0");
            else if (c.equals("cmd bluetooth_manager enable")) sys.put("bluetooth_on", apm ? "2" : "1");
            else if (c.equals("cmd connectivity airplane-mode enable")) { sys.put("airplane_mode_on", "1"); if ("1".equals(sys.get("wifi_on"))) sys.put("wifi_on", "3"); if ("1".equals(sys.get("bluetooth_on"))) sys.put("bluetooth_on", "0"); }
            else if (c.equals("cmd connectivity airplane-mode disable")) { sys.put("airplane_mode_on", "0"); String w = sys.get("wifi_on"); if ("3".equals(w) || "2".equals(w)) sys.put("wifi_on", "1"); if ("2".equals(sys.get("bluetooth_on"))) sys.put("bluetooth_on", "1"); }
            else if (c.equals("service call sensor_privacy 6")) return "Result: Parcel(00000000 0000000" + sys.get("sensors") + "   '........')";
            else if (c.startsWith("service call sensor_privacy 9 i32 ")) sys.put("sensors", c.substring(c.length() - 1));
            else if (c.startsWith("cmd power set-mode ")) sys.put("low_power", c.substring(c.length() - 1));
            return "";
    }
    static void sleepCycles(Map<String, String> sys, int[] crashAt, int[] n) {
        Map<String, String> c0 = new HashMap<>(cfg); cfg.put("sleep_freeze", "0"); Properties st0 = state; state = new Properties(); boolean sl0 = slept;
        try {
            String[][] starts = {{"1", "1", "0", "0", "0"}, {"0", "0", "0", "0", "0"}, {"3", "0", "1", "0", "0"}, {"2", "2", "1", "1", "1"}, {"1", "0", "0", "1", "0"}, {"0", "1", "0", "0", "1"}}; // wifi bt airplane sensors-off saver
            for (String[] v : starts) for (int crash = -1; crash < 14; crash++) {
                sys.clear(); sys.put("wifi_on", v[0]); sys.put("bluetooth_on", v[1]); sys.put("airplane_mode_on", v[2]); sys.put("sensors", v[3]); sys.put("low_power", v[4]);
                Map<String, String> before = new HashMap<>(sys); state.clear(); slept = false;
                for (int cycle = 0; cycle < (crash < 0 ? 3 : 1); cycle++) {
                    n[0] = 0; crashAt[0] = crash;
                    try { sleepEnter(); } catch (IllegalStateException killed) { slept = state.getProperty("slept") != null; } // the restarted daemon reads gov.state
                    crashAt[0] = -1;
                    if (crash < 0 && (wifiOn(sys.get("wifi_on")) || wifiOn(sys.get("bluetooth_on")) || !"1".equals(sys.get("airplane_mode_on")) || !"1".equals(sys.get("sensors")))) throw new AssertionError("sleep didn't switch off " + sys);
                    if (slept) { sleepExit(); Thread t = wakeT; if (t != null) t.join(); }
                    if (!sys.equals(before)) throw new AssertionError("restore " + Arrays.toString(v) + " crash " + crash + " cycle " + cycle + ": " + before + " -> " + sys);
                    if (state.getProperty("slept") != null) throw new AssertionError("stale sleep record");
                }
                if (crash >= 0) continue;
                // killed during the wake's radio calls: the record must survive so the restarted daemon finishes the restore
                Thread.UncaughtExceptionHandler h0 = Thread.getDefaultUncaughtExceptionHandler(); Thread.setDefaultUncaughtExceptionHandler((th, e) -> { });
                try { for (int wc = 0; wc < 6; wc++) {
                    sys.clear(); sys.putAll(before); state.clear(); slept = false; n[0] = 0; crashAt[0] = -1;
                    sleepEnter(); n[0] = 0; crashAt[0] = wc; sleepExit(); Thread t = wakeT; if (t != null) t.join(); crashAt[0] = -1;
                    slept = state.getProperty("slept") != null; // daemon restart
                    if (slept) { sleepExit(); t = wakeT; if (t != null) t.join(); }
                    if (!sys.equals(before)) throw new AssertionError("restore after a kill mid-wake " + wc + " " + Arrays.toString(v) + ": " + before + " -> " + sys);
                } } finally { Thread.setDefaultUncaughtExceptionHandler(h0); }
            }
        } catch (InterruptedException e) { throw new AssertionError(e); }
        finally { shHook = null; cfg.clear(); cfg.putAll(c0); state = st0; slept = sl0; }
        { // mem_tune: off at start touches nothing, on keeps the kernel's values, off writes exactly those back, also after a daemon restart
            String l0 = LRU, p0 = PCL; Properties s0 = state; Map<String, String> k0 = new HashMap<>(cfg); int m0 = memTuned;
            try { File a = File.createTempFile("lru", null), b = File.createTempFile("pcl", null); a.deleteOnExit(); b.deleteOnExit(); LRU = a.getPath(); PCL = b.getPath();
                java.nio.file.Files.write(a.toPath(), "0x0007".getBytes()); java.nio.file.Files.write(b.toPath(), "3".getBytes()); state = new Properties();
                cfg.put("mem_tune", "0"); memTuned = -1; memTune(); if (!"0x0007".equals(read(LRU)) || !"3".equals(read(PCL))) throw new AssertionError("mem_tune off touched the kernel");
                cfg.put("mem_tune", "1"); memTune(); if (!"y".equals(read(LRU)) || !"0".equals(read(PCL))) throw new AssertionError("mem_tune on");
                memTuned = -1; memTune(); // daemon restart while on: the record stays the kernel's, not ours
                cfg.put("mem_tune", "0"); memTune(); if (!"0x0007".equals(read(LRU)) || !"3".equals(read(PCL)) || state.getProperty("memtune") != null) throw new AssertionError("mem_tune restore " + read(LRU) + " " + read(PCL));
            } catch (IOException e) { throw new AssertionError(e); }
            finally { LRU = l0; PCL = p0; state = s0; cfg.clear(); cfg.putAll(k0); memTuned = m0; }
        }
        { // input boost: off in a game, the kernel's exact value back after, also after a daemon restart mid-game
            String i0 = IBF; Properties s0 = state; String sp = sPkg; boolean co = clocksOwned; int b0 = ibOff;
            try { File a = File.createTempFile("inboost", null); a.deleteOnExit(); IBF = a.getPath(); state = new Properties();
                java.nio.file.Files.write(a.toPath(), "1228800 0 0 0 0 0 0 0".getBytes());
                sPkg = null; clocksOwned = false; ibOff = -1; inputBoost(); if (!"1228800 0 0 0 0 0 0 0".equals(read(IBF))) throw new AssertionError("input boost touched outside a game");
                sPkg = "x.game"; clocksOwned = true; inputBoost(); if (!"0 0 0 0 0 0 0 0".equals(read(IBF))) throw new AssertionError("input boost on in game: " + read(IBF));
                ibOff = -1; inputBoost(); // daemon restart mid-game: the record stays the kernel's, not our zeros
                sPkg = null; inputBoost(); if (!"1228800 0 0 0 0 0 0 0".equals(read(IBF)) || state.getProperty("inboost") != null) throw new AssertionError("input boost restore " + read(IBF));
            } catch (IOException e) { throw new AssertionError(e); }
            finally { IBF = i0; state = s0; sPkg = sp; clocksOwned = co; ibOff = b0; }
        }
        { // game screen/sound: the values from before the game come back after a daemon died mid-game (record in gov.state)
            Properties sq = state; Map<String, String> ss = new HashMap<>(); List<String> calls = new ArrayList<>(); int sc = satCur;
            String ub = user.getProperty("g.test.bri"), us = user.getProperty("g.test.sat");
            try { state = new Properties(); ss.put("screen_brightness", "100"); ss.put("screen_brightness_mode", "1"); satCur = 110;
                shHook = c -> { String[] w = c.trim().split(" "); if (c.startsWith("settings get system ")) return ss.getOrDefault(w[3], "null");
                    if (c.startsWith("settings put system ")) { ss.put(w[3], w[4]); return ""; } calls.add(c); return ""; };
                user.setProperty("g.test.bri", "200"); user.setProperty("g.test.sat", "150"); slStart("g.test");
                if (!"200".equals(ss.get("screen_brightness")) || !"0".equals(ss.get("screen_brightness_mode")) || satCur != 150) throw new AssertionError("game values " + ss + " sat " + satCur);
                preVals = null; preBriMode = null; satCur = 150; slRecover(); // the daemon died: memory gone, gov.state kept
                if (!"100".equals(ss.get("screen_brightness")) || !"1".equals(ss.get("screen_brightness_mode")) || satCur != 110 || state.getProperty("slpre") != null) throw new AssertionError("recover " + ss + " sat " + satCur);
                state.setProperty("slpre", "garbage"); slRecover(); if (state.getProperty("slpre") != null) throw new AssertionError("bad record kept");
            } finally { state = sq; shHook = null; satCur = sc; preVals = null; preBriMode = null;
                if (ub == null) user.remove("g.test.bri"); else user.setProperty("g.test.bri", ub); if (us == null) user.remove("g.test.sat"); else user.setProperty("g.test.sat", us); }
        }
        { // filter colour vs Android's night light: Android's wins (nothing sent while it's on, never an identity over it), ours returns after
            Properties sq = state; String fo = fltOn; boolean cs = colourSet, sbv = standby; int n0 = fltSends; String[] night = {"0"};
            try { state = new Properties(); standby = false; colourSet = false; fltOn = "vivid"; tintAt = 0;
                shHook = c -> c.startsWith("settings get secure night_display_activated") ? night[0] : c.startsWith("settings get secure") ? "null" : "";
                colourApply(); if (!colourSet || fltSends != n0 + 1) throw new AssertionError("filter on");
                night[0] = "1"; tintAt = 0; colourApply(); if (colourSet || fltSends != n0 + 1) throw new AssertionError("night light: ours must step aside without sending");
                tintAt = 0; colourApply(); if (fltSends != n0 + 1) throw new AssertionError("night light: no identity over it");
                night[0] = "0"; tintAt = 0; colourApply(); if (!colourSet || fltSends != n0 + 2) throw new AssertionError("filter back after night light");
                fltOn = "off"; colourApply(); if (colourSet || fltSends != n0 + 3 || state.getProperty("flt") != null) throw new AssertionError("filter off");
            } finally { state = sq; fltOn = fo; colourSet = cs; standby = sbv; shHook = null; tintAt = 0; tintNoted = false; }
        }
        { // shown clock: Android's 12/24 choice, the current zone (a zone change shows at once), no change of the time itself
            TimeZone z0 = TimeZone.getDefault(); boolean cz = clk24; long a0 = clkAt;
            try { TimeZone.setDefault(TimeZone.getTimeZone("UTC")); Date d = new Date(13 * 3600_000L + 5 * 60_000L); // 13:05 UTC
                clkAt = Long.MAX_VALUE; clk24 = true; String a = clockText(d); clk24 = false; String b = clockText(d);
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata")); clk24 = true; String k = clockText(d); // +5:30 = 18:35
                if (!"13:05".equals(a) || !"1:05".equals(b) || !"18:35".equals(k)) throw new AssertionError("clock " + a + " " + b + " " + k);
            } finally { TimeZone.setDefault(z0); clk24 = cz; clkAt = a0; }
        }
        System.out.println("restore ok");
        // audio hold: only the frozen game's playing players are paused, and only those come back (the game's own pause stays)
        List<Object> ps = Arrays.asList(new FakePlayer(10, 1, PLAYER_STARTED), new FakePlayer(10, 2, PLAYER_PAUSED), new FakePlayer(20, 3, PLAYER_STARTED));
        cfgHook = () -> ps;
        try { audHold(" 10 11"); int[] st = new int[3]; for (int i = 0; i < 3; i++) st[i] = ((FakePlayer) ps.get(i)).state;
              if (st[0] != PLAYER_PAUSED || st[1] != PLAYER_PAUSED || st[2] != PLAYER_STARTED || !audHeld.equals(Collections.singleton(1))) throw new AssertionError("audio hold " + Arrays.toString(st) + " " + audHeld);
              audRelease(); for (int i = 0; i < 3; i++) st[i] = ((FakePlayer) ps.get(i)).state;
              if (st[0] != PLAYER_STARTED || st[1] != PLAYER_PAUSED || st[2] != PLAYER_STARTED || !audHeld.isEmpty()) throw new AssertionError("audio release " + Arrays.toString(st)); }
        finally { cfgHook = null; audHeld.clear(); }
        System.out.println("audio hold ok");
    }
    public static class FakePlayer { int pid, piid, state; FakePlayer(int a, int b, int c) { pid = a; piid = b; state = c; }
        public int getClientPid() { return pid; } public int getPlayerInterfaceId() { return piid; } public int getPlayerState() { return state; }
        public Object getPlayerProxy() { return new FakeProxy(); } public class FakeProxy { public void pause() { state = PLAYER_PAUSED; } public void start() { state = PLAYER_STARTED; } } }
    // the Thor's clusters for the PC test (frequency tables read from the device 2026-12-12; core_ctl paths left null = nothing written)
    static java.nio.channels.FileLock instLock; // held for the daemon's life: unreferenced, the GC closed the file and the lock was gone (seen 2026-12-12: no fd on the running daemon)
    static void pcDoms() {
        long[][] t = {{307200, 441600, 556800, 672000, 787200, 902400, 1017600, 1113600, 1228800, 1344000, 1459200, 1555200, 1670400, 1785600, 1900800, 2016000},
            {499200, 614400, 729600, 844800, 940800, 1056000, 1171200, 1286400, 1401600, 1536000, 1651200, 1785600, 1920000, 2054400, 2188800, 2323200, 2457600, 2592000, 2707200, 2803200},
            {595200, 729600, 864000, 998400, 1132800, 1248000, 1363200, 1478400, 1593600, 1708800, 1843200, 1977600, 2092800, 2227200, 2342400, 2476800, 2592000, 2726400, 2841600, 2956800, 3187200},
            {124800000, 220000000, 295000000, 348000000, 401000000, 475000000, 550000000, 615000000, 692000000}};
        int[][] cpus = {{0, 1, 2}, {3, 4, 5, 6}, {7}, null}; String[] nm = {"cpu0", "cpu3", "cpu7", "gpu"}; int[] mp = {0, 2, 1, 0};
        doms.clear(); if (learn == null) learn = new Properties(); if (state == null) state = new Properties();
        for (int i = 0; i < 4; i++) { Dom d = new Dom(); d.name = nm[i]; d.f = t[i]; d.cpus = cpus[i]; d.gpu = i == 3; d.maxPark = mp[i]; d.top = d.cap = d.tceil = d.f.length - 1; doms.add(d); if (d.gpu) gpuDom = d; }
    }
    static void selfTest() {
        { String dump = "Output thread 0x1, name AudioOut_D, tid 1, type 0 (MIXER):\n  Standby: no\n            numTracks=1 writeErrors=0 underruns=64 overruns=2\nOutput thread 0x2, name AudioOut_15:\n  Standby: yes\n            numTracks=0 writeErrors=0 underruns=9 overruns=0\n";
          if (mixUnder(dump) != 64) throw new AssertionError("mixer underruns " + mixUnder(dump)); System.out.println("audio watch ok"); }
        { List<float[]> r = vParse("0.74,0,0.26,0.32;0,0,1,1;bad;0.5,0.5,0.9,0.9;0.1,0.1,0.01,0.5"); // v5.8 Top screen views: kept per game, laid out on the bottom screen
          if (r.size() != 2 || !vFormat(r).equals("0.7400,0.0000,0.2600,0.3200;0.0000,0.0000,1.0000,1.0000")) throw new AssertionError("views parse " + vFormat(r));
          float[][] one = vLayout(r.subList(0, 1), 1920, 1080, 0, 0, 1240, 1080, 12); // a minimap: as wide as the bottom screen, centred
          if (one.length != 1 || Math.abs(one[0][2] - one[0][0] - 1240) > 1 || Math.abs((one[0][1] + one[0][3]) / 2 - 540) > 1) throw new AssertionError("views one " + Arrays.toString(one[0]));
          List<float[]> four = vParse("0,0,.5,.5;.5,0,.5,.5;0,.5,.5,.5;.5,.5,.5,.5"); float[][] d4 = vLayout(four, 1920, 1080, 0, 0, 1240, 1080, 12);
          for (int i = 0; i < 4; i++) for (int j = i + 1; j < 4; j++) if (d4[i][0] < d4[j][2] - 0.5f && d4[j][0] < d4[i][2] - 0.5f && d4[i][1] < d4[j][3] - 0.5f && d4[j][1] < d4[i][3] - 0.5f) throw new AssertionError("views overlap " + i + " " + j);
          for (float[] q : d4) if (q[0] < -0.5f || q[1] < -0.5f || q[2] > 1240.5f || q[3] > 1080.5f) throw new AssertionError("views outside " + Arrays.toString(q));
          float[][] d3 = vLayout(vParse("0,0,1,1;.74,0,.26,.32;0,.68,.26,.32"), 1920, 1080, 0, 0, 1240, 1080, 12); if (d3[0][2] - d3[0][0] < d3[1][2] - d3[1][0]) throw new AssertionError("views big cell");
          List<float[]> dr = vParse("0,0,.5,.5"); dr.add(vNew(.5f, .5f, 0, 0)); float[][] dz = vLayout(dr, 1920, 1080, 0, 0, 1240, 1080, 12); // v5.8.1 crash: a view being drawn (0 x 0) beside another
          for (float[] q : dz) if (q == null || Float.isNaN(q[0])) throw new AssertionError("views zero size");
          List<float[]> pl = vParse("0,0,.5,.5,0.1,0.2,0.5;.5,.5,.5,.5;0,0,1,1,0.9,0.9,1"); // placed, automatic, too big + off screen
          if (pl.size() != 3 || !vFormat(pl).startsWith("0.0000,0.0000,0.5000,0.5000,0.1000,0.2000,0.5000;0.5000,0.5000,0.5000,0.5000;")) throw new AssertionError("views placed parse " + vFormat(pl));
          float[][] dp = vPlace(pl, 1920, 1080, 1240, 1080, 14, 12);
          if (Math.abs(dp[0][0] - 124) > 0.5f || Math.abs(dp[0][1] - 216) > 0.5f || Math.abs(dp[0][2] - dp[0][0] - 620) > 0.5f || Math.abs((dp[0][3] - dp[0][1]) - 620 * 9 / 16f) > 0.5f) throw new AssertionError("views placed " + Arrays.toString(dp[0]));
          if (dp[2][0] < -0.5f || dp[2][1] < -0.5f || dp[2][2] > 1240.5f || dp[2][3] > 1080.5f) throw new AssertionError("views placed outside " + Arrays.toString(dp[2]));
          List<float[]> fl = vParse("0,0,.26,.32,0,0,0.5;0,.68,.26,.32,0,0.6,0.4;.3,.3,.4,.4"); vFill(fl, 1920, 1080, 1240, 1080, 14); float[][] df = vPlace(fl, 1920, 1080, 1240, 1080, 14, 14); // a new view beside two moved ones
          if (fl.get(2)[6] <= 0 || df[2][2] - df[2][0] < 300) throw new AssertionError("views fill " + Arrays.toString(df[2]));
          for (int i = 0; i < 2; i++) if (df[i][0] < df[2][2] && df[2][0] < df[i][2] && df[i][1] < df[2][3] && df[2][1] < df[i][3]) throw new AssertionError("views fill overlap " + i);
          float[] mp = vMap(new float[]{.74f, 0, .26f, .32f}, new float[]{100, 50, 600, 50 + 500 * .32f * 1080 / (.26f * 1920)}, 1920, 1080); // v5.9 touches: a view's centre lands on its part's centre on the top screen
          if (Math.abs(vTopX(mp, 350, 1920) - (.74f + .13f) * 1920) > 1.5f || Math.abs(vTopY(mp, 50 + 250 * .32f * 1080 / (.26f * 1920), 1080) - .16f * 1080) > 1.5f || vTopX(mp, -5000, 1920) != 0) throw new AssertionError("views touch map");
          if (vCover(new float[][]{{0, 0, 1240, 1080}}, 1240, 1080) < 0.99f || vCover(new float[][]{{0, 0, 620, 1080}}, 1240, 1080) > 0.51f) throw new AssertionError("views cover");
          System.out.println("views layout ok"); }
        { int[] h = new int[251]; h[16] = 990; h[33] = 9; h[100] = 1; if (ftPct(h, 0.99) != 16 || ftPct(h, 0.999) != 33 || ftPct(new int[251], 0.99) != 0) throw new AssertionError("frame time percentiles"); System.out.println("history ok"); } // v5.6 1% / 0.1% lows
        { Properties u0 = user; String p0 = sPkg, g0 = topGame; try { user = new Properties(); user.setProperty("x.emu.flt", "crt"); user.setProperty("x.emu#Game_B.flt", "lcd"); sPkg = "x.emu"; // v5.6 per-game filters
            topGame = "Game A"; String a = fltOf("x.emu"); topGame = "Game B"; String b = fltOf("x.emu"); topGame = null; String c = fltOf("x.emu"), k = fltKey("x.emu"); topGame = "Game B"; String k2 = fltKey("x.emu"), o = fltOf("other.app");
            if (!"off".equals(a) || !"lcd".equals(b) || !"crt".equals(c) || !"x.emu".equals(k) || !"x.emu#Game_B".equals(k2) || !"off".equals(o)) throw new AssertionError("per-game filter " + a + b + c + k + k2 + o); System.out.println("filters per game ok"); { Map<Integer, Long> m0 = new HashMap<>(), m1 = new HashMap<>(); m0.put(10100, 1000L); m0.put(10200, 5000L); m1.put(10100, 61000L); m1.put(10200, 5500L); m1.put(10300, 9000L); // v5.6 drain: CPU used between snapshots, most first
            List<long[]> t = cpuTop(m0, m1, new HashSet<>(Arrays.asList(10300))); if (t.size() != 2 || t.get(0)[0] != 10100 || t.get(0)[1] != 60000 || t.get(1)[1] != 500) throw new AssertionError("cpuTop"); System.out.println("drain ok"); }
            { String E = "org.mupen64plusae.v3.alpha", sk0 = sKey; user = new GameProps(); user.setProperty(E + ".led", "dark"); // the emulator-wide value (set in the menu)
              sPkg = E; sKey = E + "#Mario_Kart_64.z64"; user.setProperty(E + ".flt", "crt"); String a1 = gget(E, "flt", "off"), l1 = gget(E, "led", "x"), fa = fltOf(E);
              sKey = E + "#Zelda.z64#fg2"; String a2 = gget(E, "flt", "off"), f2 = user.getProperty(E + ".fg", "off"); user.setProperty(E + ".fg", "2"); user.setProperty(E + ".flt", "lcd");
              sKey = E + "#Mario_Kart_64.z64"; String a3 = gget(E, "flt", "off"); sKey = null; sPkg = null; String a4 = gget(E, "flt", "off"), l4 = gget(E, "led", "x"), f4 = gget(E, "fg", "off");
              sKey = sk0; boolean st = "crt".equals(user.getProperty(E + "#Mario_Kart_64.z64.flt")) && "lcd".equals(user.getProperty(E + "#Zelda.z64.flt"));
              if (!"crt".equals(a1) || !"x".equals(l1) || !"crt".equals(fa) || !"off".equals(a2) || !"off".equals(f2) || !"crt".equals(a3) || !"off".equals(a4) || !"dark".equals(l4) || !"2".equals(f4) || !st)
                  throw new AssertionError("per-game settings " + a1 + l1 + fa + a2 + f2 + a3 + a4 + l4 + f4 + st); System.out.println("settings per game ok");
              String V = DD, g1 = topGame, v0 = vis[0]; vis[0] = V; topGame = "isaac-ng"; user.setProperty(V + ".views", "a"); topGame = "Megabonk"; String vm = user.getProperty(V + ".views"); topGame = null; String vn = user.getProperty(V + ".views"); vis[0] = v0; topGame = g1; // launcher games: own views
              if (vm != null || vn != null || !"a".equals(user.getProperty(V + "#isaac-ng.views"))) throw new AssertionError("launcher views per game " + vm + vn); System.out.println("launcher settings per game ok"); }
          } finally { user = u0; sPkg = p0; topGame = g0; } } // v5.6 sound fix: only playing threads count
        // clock read-back: applied / kernel thermal holds it lower (min clamps to that max) / our cap not in force / someone's floor / unreadable
        if (!cpuOk(1785600, 499200, 1785600, 499200) || !cpuOk(1228800, 1228800, 1785600, 1785600) || cpuOk(2803200, 499200, 1785600, 499200)
            || cpuOk(1785600, 1536000, 1785600, 499200) || cpuOk(-1, -1, 1785600, 499200) || !capOk(1785600, 1785600) || capOk(2803200, 1785600) || capOk(-1, 1785600)) throw new AssertionError("clock read-back");
        long s = 1_000_000_000L; long[] t = new long[61];
        for (int i = 0; i < 61; i++) t[i] = 10 * s + i * 16_666_667L; // 60 fps
        int[] w = window(t, 10 * s + 60 * 16_666_667L, 60);
        if (w[0] != 60 || w[1] != 0) throw new AssertionError("60fps window " + Arrays.toString(w));
        if (window(null, 10 * s, 60).length != 3) throw new AssertionError("window of a gone layer must have 3 fields (sample() reads [2])");
        { long[] j = new long[200]; for (int i = 0; i < 200; i++) j[i] = 10 * s + i * 8_333_333L + (i % 2 == 0 ? 700_000L : -700_000L); // 120 fps, 0.7 ms jitter, sampled 30 ms after the last
          int f120 = window(j, j[199] + 30_000_000L, 120)[0]; if (f120 != 120) throw new AssertionError("120fps window " + f120);
          int stall = window(t, 10 * s + 60 * 16_666_667L + 400_000_000L, 60)[0]; if (stall > 37 || stall < 34) throw new AssertionError("stall window " + stall); } // 400 ms with no frame: ~36 in the last second
        { long[] m = {10 * s, 10 * s + 1_000_000_000L, 10 * s + 2_000_000_000L}; // Roblox menu: 1 frame/s when nothing moves
          int[] a = window(m, m[2] + 300_000_000L, 60), b = window(m, m[2] + 20_000_000L, 60);
          if (a[2] != 1 || b[2] != 1 || a[1] != 0) throw new AssertionError("still " + Arrays.toString(a) + Arrays.toString(b));
          if (w[2] != 0 || window(t, 10 * s + 60 * 16_666_667L + 400_000_000L, 60)[2] != 0) throw new AssertionError("moving/stall read as still");
          if (!doms.isEmpty()) { double[] u0 = new double[doms.size()]; for (int i = 0; i < u0.length; i++) { u0[i] = doms.get(i).util; doms.get(i).util = 0.3; }
          long sa = stillAt, ms0 = testMs; testFrames = m; stillAt = 0; testMs = 5000; sample(m[2] + 300_000_000L); boolean idleStill = still(5000);
          doms.get(0).util = 0.92; stillAt = 0; sample(m[2] + 300_000_000L); boolean busyStill = still(5000);
          for (int i = 0; i < u0.length; i++) doms.get(i).util = u0[i]; testFrames = null; stillAt = sa; testMs = ms0;
          if (!idleStill || busyStill) throw new AssertionError("starved read as still: idle " + idleStill + " busy " + busyStill); } }
        long[] g = new long[]{0, 16_666_667L, 50_000_000L, 66_666_667L};
        if (window(g, 66_666_667L, 60)[1] != 1) throw new AssertionError("jank");
        { int t0 = target, h0 = curHz, n0 = noGain; long f0 = fullAt; List<Integer> fh = new ArrayList<>(fpsHist); boolean du = ddrUp; long tm0 = testMs; testMs = 5000000;
          target = curHz = 60; ddrUp = false; fpsHist.clear(); for (int i = 0; i < 32; i++) fpsHist.add(30); noGain = 0;
          fullAt = testMs - 20000; for (int i = 0; i < 3; i++) appLimited(); boolean kept = target == 60;
          fullAt = testMs - 70000; for (int i = 0; i < 3; i++) appLimited(); boolean lowered = target == 30;
          target = t0; curHz = h0; noGain = n0; fullAt = f0; fpsHist.clear(); fpsHist.addAll(fh); ddrUp = du; testMs = tm0;
          if (!kept || !lowered) throw new AssertionError("app-limited after full rate: kept " + kept + " lowered " + lowered); }
        if (snap(59.2, 120) != 60 || snap(118, 120) != 120 || snap(31, 60) != 30 || snap(47, 60) != -1 || snap(10, 60) != -1) throw new AssertionError("snap");
        if (tierAbove(42, 60) != 60 || tierAbove(31, 60) != 30 || tierAbove(90, 120) != 120 || tierAbove(58, 120) != 60 || tierAbove(10, 60) != 15) throw new AssertionError("tierAbove");
        if (!LAYER.matcher("SurfaceView[com.supercell.brawlstars/com.supercell.brawlstars.GameApp](BLAST)#224").matches()) throw new AssertionError("layer sv");
        if (!GN.equals(pkgOf("gndrm-scanout#1897"))) throw new AssertionError("gn layer");
        if (!DD.equals(pkgOf("droiddeck_wayland_game#2110"))) throw new AssertionError("dd layer");
        if (!GH.equals(pkgOf("GameScope direct#1055"))) throw new AssertionError("gh layer");
        if (!"hollow_knight".equals(ghExe("linker64\0/data/user/0/" + GH_LAUNCHER + "\0z:\\x.bin\0--runtime\0C:\\windows\\system32\\steam.exe\0X:\\steamapps\\common\\Hollow Knight\\hollow_knight.exe\0\0\0\0"))) throw new AssertionError("gh exe");
        if (ghExe("wine\0C:\\windows\\system32\\services.exe\0") != null) throw new AssertionError("gh not launcher");
        if (!"Cult Of The Lamb".equals(gnExe("{\"execArgs\":\"-windowed\",\"executablePath\":\"Cult Of The Lamb.exe\"}"))) throw new AssertionError("gn exe");
        if (!"Game".equals(gnExe("{\"executablePath\":\"Bin\\/Win64\\\\Game.EXE\"}"))) throw new AssertionError("gn exe dir");
        { // DroidDeck: Steam's launch line (reaper argv and the sh -c wrapper, as its console_log shows them) names the game; anything else is its menus
            String dd = "/data/data/com.droiddeck.launcher/files/linuxfs/root/.local/share/Steam/steamrtarm64/reaper";
            String[] dg = ddLaunch(dd + "\0SteamLaunch\0AppId=1708150\0--\0/data/data/x/DroidDeck-Proton 11-19.1/droiddeck-proton-wrap\0waitforexitandrun\0/root/.local/share/Steam/steamapps/common/Juice Galaxy/Juice Galaxy.exe\0");
            if (dg == null || !"Juice Galaxy".equals(dg[0]) || !"1708150".equals(dg[1])) throw new AssertionError("dd reaper " + Arrays.toString(dg));
            dg = ddLaunch("/bin/sh\0-c\0/root/.local/share/Steam/linuxarm64/steam-launch-wrapper --oom-score-adjust 900 -- " + dd + " SteamLaunch AppId=1708150 -- '/data/x/DroidDeck-Proton 11-19.1'/droiddeck-proton-wrap waitforexitandrun  '/root/.local/share/Steam/steamapps/common/Juice Galaxy/Juice Galaxy.exe'\0");
            if (dg == null || !"Juice Galaxy".equals(dg[0])) throw new AssertionError("dd sh " + Arrays.toString(dg));
            dg = ddLaunch(dd + "\0SteamLaunch\0AppId=2449813988\0--\0/x/proton\0waitforexitandrun\0Z:\\Games\\Darkwood\\Darkwood.EXE\0");
            if (dg == null || !"Darkwood".equals(dg[0])) throw new AssertionError("dd shortcut " + Arrays.toString(dg));
            dg = ddLaunch(dd + "\0SteamLaunch\0AppId=570\0--\0/root/games/dota2.sh\0"); // native game: no exe
            if (dg == null || !"app570".equals(dg[0])) throw new AssertionError("dd native " + Arrays.toString(dg));
            if (ddLaunch("/root/.local/share/Steam/steamrtarm64/steam\0-gamepadui\0-steamdeck\0") != null || ddLaunch(null) != null) throw new AssertionError("dd menu read as a game");
            ddPrefsFrom("<map>\n    <string name=\"gameCpus\">3,4,5,6,7</string>\n    <boolean name=\"gpuClockPin\" value=\"true\" />\n</map>");
            if (!ddPin || !"3,4,5,6,7".equals(ddCpus)) throw new AssertionError("dd prefs pin");
            ddPrefsFrom("<map>\n    <boolean name=\"gpuClockPin\" value=\"false\" />\n</map>");
            if (ddPin || !ddCpus.isEmpty()) throw new AssertionError("dd prefs off");
            if (!launcher(DD) || !launcher(GN) || !launcher(GH) || launcher("org.dolphinemu.dolphinemu")) throw new AssertionError("launcher set");
            String hz0 = user.getProperty(DD + ".hz"), hz1 = user.getProperty(DD + "#Juice_Galaxy.hz"); user.setProperty(DD + ".hz", "60"); user.remove(DD + "#Juice_Galaxy.hz");
            boolean inh = "60".equals(hzPref(DD + "#Juice_Galaxy")); user.setProperty(DD + "#Juice_Galaxy.hz", "auto"); boolean own = "auto".equals(hzPref(DD + "#Juice_Galaxy"));
            boolean gnNo = hzPref(GN + "#Game") == null || user.getProperty(GN + "#Game.hz") != null;
            if (hz0 == null) user.remove(DD + ".hz"); else user.setProperty(DD + ".hz", hz0); if (hz1 == null) user.remove(DD + "#Juice_Galaxy.hz"); else user.setProperty(DD + "#Juice_Galaxy.hz", hz1);
            if (!inh || !own || !gnNo) throw new AssertionError("dd hz inherit " + inh + own + gnNo);
            // DroidDeck's menu (no game running) on screen: not a game, the clocks go back to Android 3 s after the last game need
            String[] v0 = vis; String s0 = sPkg; boolean sb0 = standby; long bu0 = boostUntil, oa0 = ownAt; vis = new String[]{DD, null}; sPkg = null; standby = false; boostUntil = 0; ownAt = 0;
            String di0 = ddId, dn0 = ddName; int dp0 = ddPid; long da0 = ddAt; ddId = null; ddName = null; ddPid = 0; ddAt = System.currentTimeMillis() + 60000; // menu: no game (a real DroidDeck game may run on the device)
            boolean menuGame = gameLike(DD), first = ownWanted(1000000, true), early = ownWanted(1002000, true), late = ownWanted(1004000, true);
            // the menu gets Android's rate, never DroidDeck's app-wide one; messages name the game, not DroidDeck
            String hzA = user.getProperty(DD + ".hz"), tg0 = topGame, st0 = sTitle; int c0 = curHz, b0 = baseHz; user.setProperty(DD + ".hz", "60"); curHz = 60; baseHz = 120; topGame = null;
            boolean menuHz = idleHz(DD) == 120, menuName = nameOf(DD).equals(appName(DD));
            sPkg = DD; sTitle = "Megabonk"; boolean gameName = "Megabonk".equals(nameOf(DD)); sTitle = st0;
            if (hzA == null) user.remove(DD + ".hz"); else user.setProperty(DD + ".hz", hzA); curHz = c0; baseHz = b0; topGame = tg0;
            sPkg = "x.test"; boolean sess = ownWanted(1010000, true);
            vis = v0; sPkg = s0; standby = sb0; boostUntil = bu0; ownAt = oa0; ddId = di0; ddName = dn0; ddPid = dp0; ddAt = da0;
            if (menuGame || !first || !early || late || !sess) throw new AssertionError("menu/app clocks " + menuGame + first + early + late + sess);
            if (!menuHz || !menuName || !gameName) throw new AssertionError("dd menu hz/name " + menuHz + menuName + gameName);
        }
        if (!"org.ppsspp.ppssppduo".equals(pkgOf("org.ppsspp.ppssppduo/org.ppsspp.ppsspp.PpssppActivity#55"))) throw new AssertionError("layer win");
        long[] lat = parseLatency("16666666\n1 2 3\n0 0 0\n10 9223372036854775807 11\n\n5 6 7\n");
        if (lat == null || lat.length != 2 || lat[0] != 2 || lat[1] != 6 || vsync != 16666666) throw new AssertionError("latency " + Arrays.toString(lat));
        if (parseLatency("8333333\n") != null) throw new AssertionError("latency empty");
        long[][] stt = parseStat("cpu  1 2 3 4 5 6 7 8 9 10\ncpu0 10 1 20 100 5 1 1 0 0 0\ncpu7 1 0 0 1 0 0 0 0 0 0\nintr 5\n");
        if (stt[0] == null || stt[0][0] != 138 || stt[0][1] != 106 || stt[7][0] != 2 || stt[1] != null) throw new AssertionError("stat");
        long[] tis = parseTis("307200 15\n499200 7\n");
        if (tis.length != 4 || tis[0] != 307200 || tis[3] != 7) throw new AssertionError("tis");
        vsync = 8333333;
        cfg.put("fan_profile", "quiet");
        if (fanWant(40, true, 85) != FAN_MIN || fanWant(82, true, 85) != FAN_MAX || fanWant(40, false, 85) != 0) throw new AssertionError("fan curve");
        System.out.println("selftest ok");
    }

    public static void main(String[] a) throws Exception {
        { Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler(); // logcat is off on this unit: an uncaught UI-thread exception was a silent SIGKILL (exit 137)
          Thread.setDefaultUncaughtExceptionHandler((th, e) -> { try { java.io.StringWriter w = new java.io.StringWriter(); e.printStackTrace(new java.io.PrintWriter(w)); log("CRASH in " + th.getName() + ": " + w); if (testing) System.out.println("CRASH in " + th.getName() + ": " + w); else try (FileWriter cw = new FileWriter(D + "/crash.log", true)) { cw.write("=== " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + " governor crash in thread " + th.getName() + "\n" + w + "\n"); } } catch (Throwable t) { } if (prev != null) prev.uncaughtException(th, e); else System.exit(10); }); }
        if (a.length == 3 && a[0].equals("zip")) { // v5.6 error reports: `ThorGov zip <out.zip> <dir>` (the Thor has no zip binary; GitHub takes .zip)
            File[] fs = new File(a[2]).listFiles(); if (fs == null) System.exit(1); Arrays.sort(fs);
            try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(new FileOutputStream(a[1]))) { byte[] b = new byte[65536];
                for (File x : fs) { if (!x.isFile()) continue; z.putNextEntry(new java.util.zip.ZipEntry(x.getName())); try (FileInputStream in = new FileInputStream(x)) { for (int n; (n = in.read(b)) > 0; ) z.write(b, 0, n); } z.closeEntry(); } }
            System.out.println("ok"); System.exit(0); }
        if (a.length > 0 && a[0].equals("pctest")) { testing = true; try { selfTest(); restoreTest(); pcDoms(); ctlTest(); System.out.println("control ok"); } catch (Throwable t) { t.printStackTrace(); System.exit(1); } System.out.println("pctest ok"); return; } // pure logic + simulated system, runs on a PC JVM against the stubs
        if (a.length > 0 && a[0].equals("test")) { testing = true; // never write the real gov.log
            selfTest(); init();
            if (on("gov") && !doms.isEmpty()) { Properties l0 = learn; int[] c0 = new int[doms.size()], p0 = new int[doms.size()], fl0 = new int[doms.size()], fa0 = new int[doms.size()]; boolean se0 = searching;
                for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); c0[i] = d.cap; p0[i] = d.park; fl0[i] = d.floorLvl; fa0[i] = d.failLvl; } try { learn = new Properties(); int n = doms.size(); StringBuilder sb = new StringBuilder(); // v5.6 smarter start: seeded from the other refresh rate
                for (Dom d : doms) sb.append(d.f[Math.max(0, d.top - 4)]).append(','); for (int i = 0; i < n; i++) sb.append("0,"); sb.append("0,0"); learn.setProperty("x.test@120", sb.toString());
                initCaps("x.test", 60); for (Dom d : doms) if (d.cap != Math.max(d.top / 2, d.top - 4)) throw new AssertionError("seed 60 " + d.cap + " top " + d.top);
                learn = new Properties(); learn.setProperty("x.test@60", sb.toString()); initCaps("x.test", 120); for (Dom d : doms) if (d.cap != Math.min(d.top, Math.max(d.top / 2, d.top - 4) + 2)) throw new AssertionError("seed 120 " + d.cap);
                learn = new Properties(); initCaps("x.test", 120); for (Dom d : doms) if (d.cap != Math.max(0, d.top - 2)) throw new AssertionError("generic " + d.cap);
                System.out.println("seed ok"); } finally { learn = l0; searching = se0; for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); d.cap = c0[i]; d.park = p0[i]; d.floorLvl = fl0[i]; d.failLvl = fa0[i]; } markDirty(); } }
            for (Method m : Class.forName("android.app.IActivityTaskManager").getMethods()) if (m.getName().equals("getTasks")) System.out.println("getTasks" + Arrays.toString(m.getParameterTypes()));
            System.out.println("doms: " + capStr() + " temps cpu=" + maxT(cpuZ) + " gpu=" + maxT(gpuZ) + " hz=" + curHz + " screen=" + interactive());
            String[] v = visibleTop(); System.out.println("visible top=" + v[0] + " bottom=" + v[1]);
            Set<String> c = new HashSet<>(); if (v[0] != null) c.add(v[0]); if (v[1] != null) c.add(v[1]);
            for (String l : layersOf(c)) System.out.println("layer " + l + " fps=" + window(presents(l), System.nanoTime(), 60)[0]);
            sampleUtil(); Thread.sleep(500); sampleUtil();
            for (Dom d : doms) System.out.println(d.name + " util=" + Math.round(d.util * 100) + "% steps=" + d.f.length);
            for (Dom d : doms) if (d.cc != null) System.out.println(d.name + " core_ctl park<=" + d.maxPark + " min0=" + d.ccMin0);
            if (doms.get(1).maxPark != 2 || doms.get(2).maxPark != 1 || doms.get(0).cc != null) throw new AssertionError("core_ctl parking domains");
            { Dom g = doms.get(3); int c0 = g.cap = Math.max(1, g.top - 1); standbyCaps(); if (g.cap != 0 || doms.get(1).park != 2) throw new AssertionError("standby lowest");
              standbyRestore(); if (g.cap != c0 || doms.get(1).park != 0 || sbCaps != null) throw new AssertionError("standby restore"); g.cap = g.top; System.out.println("standby clocks ok"); }
            { // ambient colour: a pure red left half / grey right half; then one real 16x9 capture of the top screen
              int[] t = new int[16 * 9]; float[] o = new float[3]; for (int k = 0; k < t.length; k++) t[k] = k % 16 < 8 ? 0xFFFF0000 : 0xFF808080;
              { ambColour(t, 16, 9, 0, 8, o); if (!(o[0] > 200 && o[1] < 1 && o[2] < 1)) throw new AssertionError("ambient red " + o[0] + "," + o[1] + "," + o[2]);
                ambColour(t, 16, 9, 8, 16, o); if (!(o[0] == o[1] && o[1] == o[2] && o[0] > 0)) throw new AssertionError("ambient grey"); }
              try { capture(0); long c0 = System.nanoTime(); for (int k = 0; k < 5; k++) capture(0); System.out.println("capture " + (System.nanoTime() - c0) / 5000000 + " ms"); } catch (Throwable e) { }
              try { System.out.println("ambient capture " + (ambSample() ? (int) ambTgt[0][0] + "," + (int) ambTgt[0][1] + "," + (int) ambTgt[0][2] + " | " + (int) ambTgt[1][0] + "," + (int) ambTgt[1][1] + "," + (int) ambTgt[1][2] : "none")); } catch (Throwable e) { System.out.println("ambient capture failed: " + (e instanceof InvocationTargetException ? e.getCause() : e)); }
              System.out.println("ambient ok"); }
            quiet = true; // thermal ceiling: limit-2 trims all but little, the limit trims little too, cool-down restores
            temp = 78; thermalGuard(100000, 80);
            if (doms.get(0).tceil != doms.get(0).top || doms.get(1).tceil != doms.get(1).top - 1 || gpuDom.tceil != gpuDom.top - 1) throw new AssertionError("thermal 78");
            temp = 80; thermalGuard(101500, 80);
            if (doms.get(0).tceil != doms.get(0).top - 1 || doms.get(2).tceil != doms.get(2).top - 2) throw new AssertionError("thermal 80");
            String sp = sPkg; sPkg = "hold.test"; temp = 70; for (int i = 0; i < 3; i++) thermalGuard(110000 + i * 11000L, 80);
            if (doms.get(2).tceil != doms.get(2).top - 2) throw new AssertionError("thermal hold in session");
            sPkg = null; for (int i = 0; i < 3; i++) thermalGuard(150000 + i * 11000L, 80);
            sPkg = "bound.test"; bound = 1; temp = 78; thermalGuard(200000, 80); // GPU-bound: 78 trims mid/big, spares the GPU
            if (gpuDom.tceil != gpuDom.top || doms.get(1).tceil != doms.get(1).top - 1) throw new AssertionError("thermal spares bottleneck");
            temp = 80; thermalGuard(201500, 80); if (gpuDom.tceil != gpuDom.top - 1) throw new AssertionError("thermal limit trims bottleneck");
            for (Dom d : doms) { d.tceil = d.top; d.util = 0; } gpuDom.util = 0.95; bound = 0; for (int i = 0; i < 200; i++) learnBound();
            if (!"GPU-bound".equals(boundName())) throw new AssertionError("bound learn " + bound);
            sPkg = sp; bound = 0; boundStr = "mixed";
            gpuDom.util = 0.5; gpuDom.okU = 0.85; int ni = needIdx(gpuDom); double w = 0.5 * gpuDom.f[gpuDom.effCap()] / 0.85; // load -> clock
            if (gpuDom.f[ni] < w || ni > 0 && gpuDom.f[ni - 1] >= w) throw new AssertionError("needIdx " + ni);
            if (okClamp(0.2) != 0.6 || okClamp(1.2) != 0.95) throw new AssertionError("okClamp");
            gpuDom.util = 0; System.out.println("learn ok");
            for (Dom d : doms) if (d.tceil != d.top) throw new AssertionError("thermal recover " + d.name);
            try { ctlTest(); } catch (Throwable t) { t.printStackTrace(System.out); System.out.flush(); throw t; } System.out.println("control ok");
            { Dom b = doms.get(2); b.cap = b.top; b.floorLvl = Integer.MIN_VALUE; b.obsPrev = b.f[1]; b.obsF = b.f[0]; holdUntil = lastRaisedAt = lastLowerAt = 0; good = 40; long t = System.currentTimeMillis() + 120000;
              if (!snapDown(t) || b.cap != 2) throw new AssertionError("snapDown big " + b.cap); b.cap = 3; b.obsPrev = b.f[1]; b.obsF = 0; good = 40; lastLowerAt = 0; if (snapDown(t)) throw new AssertionError("snapDown within 1 step"); if (b.ranIdx() != 2) throw new AssertionError("ranIdx " + b.ranIdx()); b.obsPrev = 0; if (b.ranIdx() != b.top) throw new AssertionError("ranIdx no window"); b.cap = b.top; System.out.println("snap ok");
              lastLowered = b; b.obsPrev = b.f[0]; b.obsAt = 1; thawing = false; govQuietUntil = Long.MAX_VALUE; control0(System.nanoTime()); govQuietUntil = 0; thawing = false;
              if (lastLowered != null || b.obsPrev != 0 || b.obsAt != 0) throw new AssertionError("thaw: trial or standby clocks kept"); System.out.println("thaw ok"); }
            quiet = false; System.out.println("thermal ok");
            { String sp0 = sPkg; sPkg = "com.game";
              if (!demote("rip.moth.cocoonshell", 10115, 10200) || demote("com.game", 10200, 10200) || demote("com.game:render", 10200, 10200)
                  || demote("com.odin.mapping", 10100, 10200) || demote("surfaceflinger", 1000, 10200) || demote("com.android.systemui", 10091, 10200)
                  || !demote("com.graytsar.livewallpaper", 10171, 10200)) throw new AssertionError("prio pick");
              sPkg = sp0; System.out.println("prio ok"); }
            { // heat dimming on a stand-in file: steps down while hot (floor 40%), you changing it is the new base, back to it when cool
                String bl = BL0, bb = BL1; BL0 = "/data/local/tmp/bl0.test"; BL1 = "/data/local/tmp/bl1.test"; write(BL0, 1000); write(BL1, 3000); quiet = true;
                try {
                    temp = 77; for (int i = 0; i < 20; i++) topDim(300000 + i * 3000L, true, 80);
                    if (num(read(BL0), 0) != 400 || num(read(BL1), 0) != 1200) throw new AssertionError("dim floor " + read(BL0) + " " + read(BL1));
                    write(BL0, 2000); topDim(400000, true, 80); if (num(read(BL0), 0) != 800) throw new AssertionError("user change " + read(BL0));
                    temp = 72; for (int i = 0; i < 4; i++) topDim(410000 + i * 3000L, true, 80); if (num(read(BL0), 0) <= 800) throw new AssertionError("cool up " + read(BL0));
                    for (int i = 0; i < 20; i++) topDim(430000 + i * 3000L, true, 80); if (num(read(BL0), 0) != 2000 || num(read(BL1), 0) != 3000) throw new AssertionError("restored " + read(BL0) + " " + read(BL1));
                    write(BL1, BL_LOW); temp = 77; heatDimAt = 0; for (int i = 0; i < 10; i++) topDim(500000 + i * 300L, true, 80); if (num(read(BL1), 0) != BL_LOW) throw new AssertionError("Thor Manager dim kept " + read(BL1));
                } finally { BL0 = bl; BL1 = bb; quiet = false; heatDim = 1; blW[0] = blW[1] = blB[0] = blB[1] = -1; heatDimAt = 0; state.remove("bl0"); state.remove("blh1"); save(state, D + "/gov.state"); new File("/data/local/tmp/bl0.test").delete(); new File("/data/local/tmp/bl1.test").delete(); }
                System.out.println("dim ok");
                { long pr = 0; for (int bv = 1; bv <= 255; bv++) { long r = toRaw(bv); if (r < pr || r == BL_LOW || r < 1 || r > 4095) throw new AssertionError("bottom curve " + bv + " " + r); pr = r; if (bv >= 21 && bv <= 229 && Math.abs(fromRaw(r) - bv) > 1) throw new AssertionError("bottom curve back " + bv + " " + fromRaw(r)); }
                  Properties mp = new Properties(); mp.setProperty("a.b.bbri", "128"); mp.setProperty("bbri", "255"); mp.setProperty("a.b.bri", "128"); boolean m1 = botMigrate(mp), m2 = botMigrate(mp);
                  if (toRaw(255) != 4095 || Math.abs(toRaw(127.5) - 1025) > 2 || Math.abs(toRaw(51) - 129) > 2 || !m1 || m2 || Math.abs(toRaw(num(mp.getProperty("a.b.bbri"), 0)) - 2056) > 25 || !"255".equals(mp.getProperty("bbri")) || !"128".equals(mp.getProperty("a.b.bri"))) throw new AssertionError("bottom curve " + toRaw(127.5) + " " + mp);
                  System.out.println("bottom brightness curve ok"); } // issue 5
                if (Dash.grad(60, 60, 70, 78) != Dash.OK || Dash.grad(70, 60, 70, 78) != Dash.ORANGE || Dash.grad(80, 60, 70, 78) != Dash.HOT || Dash.grad(65, 60, 70, 78) == Dash.OK) throw new RuntimeException("grad");
                Properties u0 = user; user = new Properties(); int b0 = baseHz; baseHz = 120;
                if (hzOf("x.test", "x.test") != 120) throw new RuntimeException("hz: unset game must keep the system rate");
                user.setProperty("x.test.hz", "60"); if (hzOf("x.test", "x.test") != 60) throw new RuntimeException("hz: user setting ignored");
                hands.add("x.hands"); int c0 = curHz; curHz = 90; if (idleHz("x.hands") != 90 || !known("x.hands") || !isGame("x.hands")) throw new RuntimeException("hands-off: Hz touched or not a game"); hands.remove("x.hands"); curHz = c0;
                byte[] tb = new byte[16]; tb[0] = 5; tb[1] = 1; tb[8] = (byte) 0x40; tb[9] = (byte) 0x0d; tb[10] = 3; if (le(tb, 0) != 261 || le(tb, 8) != 200000) throw new RuntimeException("event time parse");
                user.setProperty("x.test.hz", "auto"); if (hzOf("x.test", "x.test") != 120 || !"auto".equals(hzSrc("x.test", "x.test"))) throw new RuntimeException("hz: auto (new game starts at 120)");
                { // adaptive auto Hz (2026-12-19): exact present cadence decides, both ways, any time in play
                  String k0 = sKey; int c1 = curHz; long v0 = vsync; long[] f0 = frames, l0 = lats; long ns0 = hzSetNs; String sl0 = sLayer; sLayer = null;
                  sKey = "x.test"; learn.remove("x.test.t60"); learn.remove("x.test.t120"); autoReset(0); hzSetNs = 0; testFrames = new long[0];
                  final long P1 = 8333333L, P2 = 16666667L; long T = 100_000_000_000L;
                  java.util.function.BiFunction<long[], long[], long[][]> fr = (gaps, lat) -> { long[] tt = new long[120], ll = new long[120]; long x = T - 119 * gaps[0]; for (int i = 0; i < 120; i++) { tt[i] = x; ll[i] = lat[i % lat.length]; x += gaps[i % gaps.length]; } return new long[][]{tt, ll}; };
                  java.util.function.BiFunction<long[][], Long, Integer> look = (f, ms) -> { frames = f[0]; lats = f[1]; testNow = f[0][119] + 1_000_000L; return hzLook(ms, testNow); };
                  // 120 Hz, locked 60 (every 2nd refresh) -> 60 after two looks
                  curHz = 120; vsync = P1; long[][] f60 = fr.apply(new long[]{2 * P1}, new long[]{P1});
                  if (look.apply(f60, 100000L) != 0 || look.apply(f60, 101000L) != 60) throw new RuntimeException("hz: locked 60 at 120 not switched");
                  long[][] f30 = fr.apply(new long[]{4 * P1}, new long[]{P1}); hzVote = 0; if (look.apply(f30, 100500L) != 0 || look.apply(f30, 101400L) != 60) throw new RuntimeException("hz: locked 30 at 120 not switched");
                  { long[][] fj = fr.apply(new long[]{P1, 2 * P1, 3 * P1, 2 * P1}, new long[]{P1}); hzVote = 0; j60At = 0;
                    if (look.apply(fj, 102000L) != 0 || look.apply(fj, 104000L) != 0 || look.apply(fj, 107000L) != 0 || look.apply(fj, 108000L) != 60) throw new RuntimeException("hz: unevenly paced 60 at 120 not switched");
                    long[][] f80 = fr.apply(new long[]{P1, 2 * P1}, new long[]{P1}); hzVote = 0; j60At = 0; if (look.apply(f80, 102000L) != 0 || look.apply(f80, 108000L) != 0 || look.apply(f80, 109000L) != 0) throw new RuntimeException("hz: 80 fps sent to 60"); hzVote = 0; j60At = 0; }
                  autoSwitch(60, 101000L); if (curHz != 60 || !"1".equals(learn.getProperty("x.test.t60")) || autoStart("x.test") != 60) throw new RuntimeException("hz: 60 not applied/learned");
                  // 60 Hz, same game capped (frames shown at once) -> stays
                  vsync = P2; hzSetNs = 0; long[][] c60 = fr.apply(new long[]{P2}, new long[]{P2 / 3});
                  if (look.apply(c60, 110000L) != 0 || look.apply(c60, 111000L) != 0) throw new RuntimeException("hz: capped 60 game sent to 120");
                  // 60 Hz, game setting raised (frames wait 2 refreshes in the queue) -> 120
                  long[][] bp = fr.apply(new long[]{P2}, new long[]{2 * P2});
                  if (look.apply(bp, 120000L) != 0 || look.apply(bp, 121000L) != 120) throw new RuntimeException("hz: held-back game kept at 60");
                  autoSwitch(120, 121000L); if (curHz != 120 || autoStart("x.test") != 120) throw new RuntimeException("hz: 120 not applied/learned");
                  // ...but still every 2nd refresh at 120 = it was an emulator's buffering: straight back to 60, queue rule off for it
                  if (qProbeAt != 121000L) throw new RuntimeException("hz: queue switch not marked as a probe");
                  vsync = P1; hzSetNs = 0; if (look.apply(f60, 122000L) != 0 || look.apply(f60, 123000L) != 60 || !"1".equals(learn.getProperty("x.test.noq"))) throw new RuntimeException("hz: buffering emulator not sent back to 60");
                  curHz = 60; vsync = P2; hzVote = 0; if (look.apply(bp, 124000L) != 0 || look.apply(bp, 125000L) != 0) throw new RuntimeException("hz: queue rule still on after it was disproved");
                  curHz = 120; vsync = P1; learn.remove("x.test.noq"); qProbeAt = 0; hzVote = 0;
                  // 120 Hz: 120 fps, 90 fps mix, a 45 fps struggle, a loading trickle -> all stay 120
                  vsync = P1; hzSetNs = 0;
                  for (long[] g : new long[][]{{P1}, {P1, 2 * P1}, {2 * P1, 3 * P1}, {3 * P1}, {P1 * 12}}) { long[][] x = fr.apply(g, new long[]{P1}); if (look.apply(x, 130000L) != 0 || look.apply(x, 131000L) != 0) throw new RuntimeException("hz: 120 content dropped (gap " + g[0] / 1000 + " us)"); }
                  // frames from before a switch don't count: locked-60 frames older than hzSetNs are ignored
                  hzSetNs = f60[0][119]; if (look.apply(f60, 140000L) != 0 || look.apply(f60, 141000L) != 0) throw new RuntimeException("hz: old-rate frames used");
                  // swap-interval game: 60 at 120, then halved to 30 at 60 Hz -> back to 120, 60 blocked
                  hzSetNs = 0; autoReset(0); look.apply(f60, 150000L); look.apply(f60, 151000L); autoSwitch(60, 151000L); vsync = P2; hzSetNs = 0;
                  long[][] h30 = fr.apply(new long[]{2 * P2}, new long[]{P2 / 3});
                  if (look.apply(h30, 153000L) != 0 || look.apply(h30, 154000L) != 120) throw new RuntimeException("hz: halved game kept at 60");
                  autoSwitch(120, 154000L); vsync = P1; hzSetNs = 0; if (look.apply(f60, 160000L) != 0 || look.apply(f60, 161000L) != 0) throw new RuntimeException("hz: 60 again after halving");
                  // flapping: a 3rd switch in 90 s holds 120
                  autoReset(0); autoSwitch(60, 200000L); autoSwitch(120, 210000L); curHz = 120; autoSwitch(60, 220000L); if (curHz != 120 || hzHoldUntil <= 220000L) throw new RuntimeException("hz: flapping not held");
                  sKey = k0; curHz = c1; vsync = v0; frames = f0; lats = l0; hzSetNs = ns0; testFrames = null; sLayer = sl0; autoReset(0);
                  learn.remove("x.test.t60"); learn.remove("x.test.noq"); learn.remove("x.test.t120"); save(learn, D + "/gov_learn.prop"); System.out.println("adaptive hz ok"); }
                { // Peanuts Native: an app on its own screens, a game only in GameActivity; its game picks its own Hz; emulator menus are apps
                  boolean pp = pnPlaying; String[] vp = visPkg.clone(), vc = visCls.clone(); long pm = pnMt; String pi = pnId, pnm = pnName;
                  pnPlaying = false; if (!launcher(PN) || gameLike(PN) || idleHz(PN) != baseHz) throw new RuntimeException("peanuts: its library counted as a game");
                  pnPlaying = true; pnMt = -2; if (!gameLike(PN) || !appHz(PN) || appHz("dev.igawa6.edenduo")) throw new RuntimeException("peanuts: its game not a game / Hz not its own");
                  String[] e = pnFirst("[{\"name\":\"Super Mario Odyssey\",\"title_id\":\"0100000000010000\"},{\"title_id\":\"01007EF00011E000\",\"name\":\"x\"}]");
                  if (e == null || !"0100000000010000".equals(e[0]) || !"Super Mario Odyssey".equals(e[1])) throw new RuntimeException("peanuts: recent game parse");
                  visPkg[0] = "dev.igawa6.edenduo"; visCls[0] = "org.yuzu.yuzu_emu.ui.main.MainActivity"; if (gameLike("dev.igawa6.edenduo")) throw new RuntimeException("emu menu counted as a game");
                  visCls[0] = "org.yuzu.yuzu_emu.activities.EmulationActivity"; if (!gameLike("dev.igawa6.edenduo")) throw new RuntimeException("emu game not a game");
                  visPkg[0] = "org.dolphinemu.dolphinemu"; visCls[0] = "org.dolphinemu.dolphinemu.features.settings.ui.SettingsActivity"; if (!onMenu("org.dolphinemu.dolphinemu")) throw new RuntimeException("emu settings not a menu");
                  visPkg[0] = "com.armsx2"; visCls[0] = "com.armsx2.MainActivity"; if (onMenu("com.armsx2")) throw new RuntimeException("armsx2 game activity read as menu");
                  visPkg[0] = "org.mupen64plusae.v3.alpha"; visCls[0] = "paulscode.android.mupen64plusae.game.GameActivity"; if (onMenu("org.mupen64plusae.v3.alpha")) throw new RuntimeException("mupen game read as menu");
                  visCls[0] = "paulscode.android.mupen64plusae.GalleryActivity"; if (!onMenu("org.mupen64plusae.v3.alpha")) throw new RuntimeException("mupen gallery not a menu");
                  pnPlaying = pp; System.arraycopy(vp, 0, visPkg, 0, 2); System.arraycopy(vc, 0, visCls, 0, 2); pnMt = pm; pnId = pi; pnName = pnm;
                  System.out.println("peanuts/menus ok"); }
                if (!"auto".equals(ug("y.unset", "hz"))) throw new RuntimeException("hz: unset game not shown as Auto");
                user = u0; baseHz = b0; System.out.println("colour/hz/hands/auto ok");
                if (!nintendo("dev.igawa6.edenduo") || !nintendo("org.dolphinemu.dolphinemu") || !nintendo("me.magnum.melonds.nightly") || nintendo("com.activision.callofduty.shooter") || nintendo("org.ppsspp.ppssppduo") || nintendo("app.gamenative") || nintendo("com.epicgames.fortnite")) throw new RuntimeException("pad");
                System.out.println("pad ok");
                { File td = new File("/data/local/tmp/eltest/files/log"); td.mkdirs();
                  write(td + "/x_log.txt", "[ 1] Config <Info> common/settings.cpp:134:LogSettings: MC Renderer.frame_gen: true\n[ 1] Config <Info> common/settings.cpp:134:LogSettings: -C Renderer.frame_gen_multiplier: 2\n[ 2] Core <Info> core/core.cpp:369:Load: Loading Luigi’s Mansion 2 HD (010048701995E000) ...\n");
                  elPkg = null; String g0 = elGame; boolean ok = emuLogAt("/data/local/tmp/eltest/files/log", "eltest");
                  if (!ok || !"Luigi's Mansion 2 HD".equals(elGame) || elGen != 2) throw new RuntimeException("emu log: " + elGame + " x" + elGen);
                  elPkg = null; elGame = g0; elGen = 1; System.out.println("emulog ok"); }
                { String js = "[{\"name\":\"Professor Layton and Pandora\\u0027s Box\",\"config\":{},\"totalPlayTime\":0},"
                    + "{\"name\":\"Cooking Mama\",\"lastPlayed\":\"Oct 15, 2026 10:45:49 PM\",\"totalPlayTime\":5000},"
                    + "{\"name\":\"New Super Mario Bros.\",\"lastPlayed\":\"Dec 12, 2026 5:48:24 AM\",\"totalPlayTime\":100}]";
                  long t0 = new java.text.SimpleDateFormat("MMM d, yyyy h:mm:ss a", Locale.US).parse("Dec 12, 2026 5:48:24 AM").getTime();
                  Map<String, Long> p0 = new HashMap<>(), p1 = new HashMap<>();
                  String ma = mdPick(js, null, p0, null, t0 + 60000), mb = mdPick(js, null, new HashMap<>(), null, t0 + 600000); // list launch 1 min ago / nothing recent
                  String mc = mdPick(js.replace("\"totalPlayTime\":0", "\"totalPlayTime\":9000"), p0, p1, "New Super Mario Bros.", t0 + 600000); // Layton's time grew
                  String md = mdPick(js.replace("\"totalPlayTime\":0", "\"totalPlayTime\":9000"), p1, new HashMap<>(), mc, t0 + 600000); // no growth: stays
                  if (!"New Super Mario Bros.".equals(ma) || mb != null || !"Professor Layton and Pandora's Box".equals(mc) || !mc.equals(md)) throw new RuntimeException("melonDS: " + ma + " / " + mb + " / " + mc + " / " + md);
                  System.out.println("melonds ok"); }
                { String dmp = "    Type     Id Active Client Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB  R dB  VS dB   Server FrmCnt  FrmRdy F Underruns  Flushed   Latency\n"
                    + "            360    yes  27660    7177     351 A  0x009 00000001 00000003  32728  3   1  2   -23     0     0     0  000C76CE   1974       0 A     69818        0   57.22 k\n"
                    + "       S    352     no   2642    6857     343 S  0x600 00000001 00000003  32000  3   e  4   -16     0     0     0  00013362  78690       0 f         0        0   59.18 k\n"
                    + "             55    yes   2642      73      26 P  0x401 00000001 00000003  48000  3   1  2  -inf    -6    -6     0  0544D7C0  24000   24000 A     36486        0  570.13 k\n";
                  int[] sr = {0}; long u = emuUnder(dmp, new HashSet<>(Arrays.asList("27660", "27661")), sr), none = emuUnder(dmp, new HashSet<>(Arrays.asList("999")), new int[1]);
                  if (u != 69818 || sr[0] != 32728 || none != -1) throw new RuntimeException("emu audio " + u + " " + sr[0] + " " + none); { String d = "            405     no  16668    7849     396 A  0x009 00000005 00000003  48000  3   1  2   -14     0     0     0  0054FBC0   4096       0 A     70528        0   55.86 k\n       S    411     no  16668    7897     402 S  0x600 00000001 00000001  44100  3   e  4   -31   -16   -16     0  00003C4B  15435       0 f         0        0   68.36 k\n             56    yes  16668   95993      27 A  0x000 00000005 00000003  48000  3   1  2   -14     0     0     0  00020940   4096    4096 A         0        0  155.30 t";
              Map<String, String> m = audTracks(d, "16668", false); if (!"no A 0054FBC0".equals(m.get("405")) || !"no S 00003C4B".equals(m.get("411")) || !audTracks(d, "16668", true).keySet().equals(new HashSet<>(Arrays.asList("56")))) throw new RuntimeException("audTracks " + m);
              if (!audStuck(new HashSet<>(Arrays.asList("405")), m, m) || audStuck(new HashSet<>(Arrays.asList("411", "56")), m, m)) throw new RuntimeException("audStuck"); }
            if (jifPct(58, 1000) != 58 || jifPct(100, 2000) != 50) throw new RuntimeException("jifPct " + jifPct(58, 1000)); System.out.println("emu audio ok"); }
                { String v0 = vis[0], tg = topGame, tt = topTitle; vis[0] = "x.emu"; topTitle = null; topGame = "Manhunt_2_USA.iso"; String t1 = gameTitle("x.emu"); topGame = "Super Mario Odyssey [0100000000010000][v0].nsp"; String t2 = gameTitle("x.emu");
                  vis[0] = v0; topGame = tg; topTitle = tt; if (!"Manhunt 2 USA".equals(t1) || !"Super Mario Odyssey".equals(t2)) throw new RuntimeException("title: " + t1 + " | " + t2); System.out.println("title ok"); }
                { fpsHist.clear(); for (int i = 0; i < 10; i++) fpsHist.add(30); fpsHist.add(60); fpsHist.add(60); for (int i = 0; i < 6; i++) fpsHist.add(0);
                  int pk = peakFps(); fpsHist.clear(); if (pk != 30) throw new RuntimeException("peakFps " + pk); System.out.println("fg base ok"); }
                { user.setProperty("x.t#G#fg2.hz", "60"); String ha = hzPref("x.t#G#fg2"), hb = hzPref("x.t#fg3"); user.remove("x.t#G#fg2.hz");
                  if (!"120".equals(ha) || !"120".equals(hb) || !"x.t#fg3".equals(fgPkgKey("x.t#G_1#fg3"))) throw new RuntimeException("fg hz " + ha + " " + hb); System.out.println("fg hz ok"); }
                { boolean ok = fgHzFor(30, 2) == 120 && fgHzFor(0, 2) == 120
                    && baseFrom(60, 4, 60, 30) == 30 && baseFrom(60, 2, 120, 0) == 30 && baseFrom(31, 1, 60, 0) == 31 && baseFrom(0, 2, 60, 30) == 30 && baseFrom(120, 4, 120, 0) == 30 && baseFrom(58, 4, 120, 31) == 31;
                  if (!ok) throw new RuntimeException("fg model"); System.out.println("fg model ok"); }
                { String m1 = memDir("content://com.android.externalstorage.documents/tree/primary%3AGames%2FSaves%2Fpsp/document/primary%3AGames%2FSaves%2Fpsp"), m2 = memDir(null), m3 = memDir("/storage/emulated/0/PSPx\n");
                  if (!"/storage/emulated/0/Games/Saves/psp".equals(m1) || !"/storage/emulated/0".equals(m2) || !"/storage/emulated/0/PSPx".equals(m3)) throw new RuntimeException("memDir " + m1 + " " + m3); System.out.println("ppsspp dir ok"); }
                { // filters: off = no change; Vivid keeps greys grey; B&W makes red grey; scanline rows dark, others clear; Game Boy maps black/white to DMG dark/light
                  float[] fv0 = fltMat("vivid"), g = fltMat("bw"), gb = fltMat("gb"), id = m(sat(1), con(1));
                  java.util.function.BiFunction<float[], float[], float[]> ap = (M, q) -> new float[]{M[0] * q[0] + M[1] * q[1] + M[2] * q[2] + M[3], M[4] * q[0] + M[5] * q[1] + M[6] * q[2] + M[7], M[8] * q[0] + M[9] * q[1] + M[10] * q[2] + M[11]};
                  float[] grey = ap.apply(fv0, new float[]{.5f, .5f, .5f}), red = ap.apply(g, new float[]{1, 0, 0}), gk = ap.apply(gb, new float[]{0, 0, 0}), gw = ap.apply(gb, new float[]{1, 1, 1});
                  boolean ok = fltMat("off") == null && Math.abs(grey[0] - grey[1]) < 1e-4 && Math.abs(grey[0] - .5f) < 1e-3 && Math.abs(red[0] - red[1]) < 1e-4 && Math.abs(red[1] - red[2]) < 1e-4
                    && Math.abs(id[0] - 1) < 1e-5 && Math.abs(id[1]) < 1e-5 && Math.abs(id[3]) < 1e-5 && gk[1] < .3f && gw[1] > .6f && gw[2] < .2f
                    && fltPx("scan", 5, 2, 100, 90) > 100 && fltPx("scan", 5, 1, 100, 90) == 0 && fltPx("film", 0, 0, 100, 90) > fltPx("film", 50, 45, 100, 90) && fltPx("vivid", 0, 0, 100, 90) == 0;
                  float[] gba = ap.apply(fltMat("gba"), new float[]{1, 1, 1}), psp = ap.apply(fltMat("psp"), new float[]{1, 1, 1}), pk = ap.apply(fltMat("pocket"), new float[]{0, 0, 0});
                  ok &= Math.abs(gba[0] - .94f) < 1e-3 && Math.abs(gba[2] - .94f) < 1e-3 && Math.abs(psp[1] - 1) < 1e-3 && pk[0] > .1f && pk[0] < .25f // handheld white = lum; Pocket black is olive
                    && fltPx("aperture", 50, 44, 100, 90) > 100 && fltPx("aperture", 49, 44, 100, 90) == 0 && !fltHasPattern("gba") && fltHasPattern("shadow") && fltHasPattern("film") && FN.length == FL.length
                    && Arrays.asList(FN).stream().allMatch(f -> f.equals("off") || fltMat(f) != null || fltHasPattern(f));
                  if (!ok) throw new RuntimeException("filters"); System.out.println("filters ok"); }
                { boolean ok = fanDutyOf(0) == 0 && fanDutyOf(1) == FAN_MIN && fanDutyOf(100) == FAN_MAX && fanPctOf(fanDutyOf(50)) == 50 && fanPctOf(0) == 0 && fanPctOf(FAN_MAX) == 100;
                  Properties uf0 = user; user = new Properties(); String spf = sPkg; sPkg = "x.test";
                  try { ok &= fanMan() == -1; user.setProperty("fan", "40"); ok &= fanMan() == 40; user.setProperty("x.test.fan", "auto"); ok &= fanMan() == -1; user.setProperty("x.test.fan", "70"); ok &= fanMan() == 70; sPkg = null; ok &= fanMan() == 40; }
                  finally { user = uf0; sPkg = spf; }
                  if (!ok) throw new RuntimeException("fan slider"); System.out.println("fan slider ok"); }
                { Properties uf0 = user, lf0 = learn; List<Dom> dk = new ArrayList<>(doms); String spf = sPkg; int sc0 = sessCap; boolean ok = true;
                  try { user = new Properties(); learn = new Properties(); doms.clear(); sPkg = "x.test";
                    sessCap = 40; ok &= capT(120) == 40 && capT(30) == 30; sessCap = 0; ok &= capT(120) == 120;
                    user.setProperty("x.test.fps", "40"); ok &= "cap".equals(hzSrc("k", "x.test")); user.remove("x.test.fps");
                    Dom g = new Dom(); g.name = "gpu"; g.gpu = true; Dom c7 = new Dom(); c7.name = "cpu7";
                    for (Dom d : new Dom[]{g, c7}) { d.top = d.cap = d.tceil = 9; d.util = 0.5; doms.add(d); }
                    pwrEma = -1; tdpAt = 0; tdpOnNow = false; tdpStep(1000, 8); ok &= !tdpOnNow && g.pceil == 999; // off by default: nothing changes
                    user.setProperty("x.test.tdp", "5"); tdpStep(1000, 8); ok &= g.pceil == 8 && c7.pceil == 9 && g.effCap() == 8; // the GPU costs most: it steps first
                    tdpStep(1200, 8); ok &= g.pceil == 8 && c7.pceil == 9; // waits 0.75 s between steps
                    for (int i = 0; i < 40; i++) tdpStep(2000 + i * 800L, 8); ok &= g.pceil >= 3 && c7.pceil >= 3 && g.pceil < 8; // never below a third
                    int sum = g.pceil + c7.pceil; for (int i = 0; i < 40; i++) tdpStep(40000 + i * 1600L, 1); ok &= g.pceil + c7.pceil > sum; // headroom: clocks come back
                    g.tceil = 4; ok &= g.ceil() == Math.min(4, g.pceil) && !canRaise(g) == (g.cap >= g.ceil() && g.park == 0); // heat ceiling still wins
                    tdpStep(200000, -1); user.remove("x.test.tdp"); tdpStep(200100, 8); ok &= g.pceil == 999 && c7.pceil == 999 && !tdpOnNow; // off again: no ceiling left
                    float[] gy = gyroStick(new float[]{0, 1, 0}, 0.5f, 0, 0), dz = gyroStick(new float[]{0.01f, 0.01f, 0}, 1, 0.2f, 0);
                    ok &= Math.abs(gy[0] + 0.5f) < 1e-6 && gy[2] == 1 && dz[2] == 0 && Math.abs(dz[0] - 0.2f) < 1e-6 && gyroStick(new float[]{-9, 9, 0}, 1, 0, 0)[0] == -1;
                    sPkg = null; learn.setProperty("x.test.play_s", "5400"); learn.setProperty("x.test.mwh", "9000"); learn.setProperty("x.test.dis_s", "3600");
                    ok &= "Played 1h 30m, avg 9.0 W".equals(played("x.test")) && "".equals(played("y.none"));
                  } finally { user = uf0; learn = lf0; doms.clear(); doms.addAll(dk); sPkg = spf; sessCap = sc0; pwrEma = -1; tdpOnNow = false; }
                  if (!ok) throw new RuntimeException("extras"); System.out.println("extras ok"); }
                try { Class<?> ie = Class.forName("android.view.InputEvent"), pc = Class.forName("android.view.MotionEvent$PointerCoords"), pp = Class.forName("android.view.MotionEvent$PointerProperties"); // turbo/gyro APIs resolve
                  Class.forName("android.hardware.input.InputManager").getMethod("injectInputEvent", ie, int.class);
                  Class.forName("android.view.KeyEvent").getConstructor(long.class, long.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class);
                  Class.forName("android.view.MotionEvent").getMethod("obtain", long.class, long.class, int.class, int.class, java.lang.reflect.Array.newInstance(pp, 0).getClass(), java.lang.reflect.Array.newInstance(pc, 0).getClass(), int.class, int.class, float.class, float.class, int.class, int.class, int.class, int.class);
                  pc.getMethod("setAxisValue", int.class, float.class);
                  Class.forName("android.hardware.SensorManager").getMethod("registerListener", Class.forName("android.hardware.SensorEventListener"), Class.forName("android.hardware.Sensor"), int.class, Class.forName("android.os.Handler"));
                  System.out.println("input apis ok"); } catch (Exception e) { throw new RuntimeException("input apis: " + e); }
                if (ctx != null) try { Object am = audioMgr(); int n = 0; // (test mode has no context)
                  for (Object pc0 : (List<?>) am.getClass().getMethod("getActivePlaybackConfigurations").invoke(am)) { pc0.getClass().getMethod("getPlayerState").invoke(pc0); pc0.getClass().getMethod("getClientUid").invoke(pc0); n++; }
                  System.out.println("bg audio ok " + n); } catch (Throwable t) { System.out.println("bg audio: " + t); t.printStackTrace(System.out); }
                { curEma = -1; curDir = ""; String d1 = battLeft("Discharging", 4000000, 5769000, 1000000), c1 = battLeft("Charging", 2769000, 5769000, 1500000), i1 = battLeft("Full", 5769000, 5769000, 200000);
                  if (!" \u00b7 4h 0m left".equals(d1) || !" \u00b7 full in 2h 0m".equals(c1) || !"".equals(i1)) throw new RuntimeException("battery left: " + d1 + "|" + c1 + "|" + i1); System.out.println("battery left ok"); }
                { double[] lo = hdrPlan(1000, 2.2), hi = hdrPlan(4095, 2.2);
                  boolean ok = lo[0] > 2.1 && lo[0] < 2.2 && lo[1] > 0.97 && hi[0] == 1 && Math.abs(hi[1] - 0.6) < 1e-9 // full boost at low brightness; at max the picture gives up only 15%
                    && hdrPlan(2000, 2.2)[1] * 2000 > lo[1] * 1000 && hi[1] * 4095 > hdrPlan(3000, 2.2)[1] * 3000 // game white follows the brightness slider all the way
                    && Math.abs(maskA(1, 1, 2.2) - (1 - Math.pow(1 / 2.2, 1 / MG))) < 1e-9 && maskA(2.2, 1, 2.2) == 0 && maskA(1, 1, 1) == 0 // normal areas back to your level, highlights unmasked
                    && hdrGain(1, 1, 3, 1, 1, 0.6) == 3 && Math.abs(hdrGain(0, 0.05, 3, 1, 1, 0.6) - 0.6) < 1e-9 && hdrGain(0, 0.6, 3, 1, 1, 0.6) == 1 && hdrGain(1, 1, 1.5, 1.5, 0.3, 1) == 1.5 /* bright area held at your level under ABL */ && blurOk() && mmOk() && shiftOk() /* white text on dark: no boost, no darkening */ && hiliteW(0.6) == 0 && hiliteW(0.95) == 1 && hiliteW(0.8) > 0.3 && hiliteW(0.8) < 0.8 && hdrMat(0, 1) == null && Math.abs(hdrMat(0.04, 1)[0] + hdrMat(0.04, 1)[3] - 1) < 1e-6;
                  if (!ok) throw new RuntimeException("hdr"); System.out.println("hdr ok"); }
                { String gap = "FocusedDisplayId: 4\n  FocusedWindows:\n    displayId=0, name='a game'\n  FocusRequests:\n    displayId=4, name='ThorTunerFocus' result='NOT_VISIBLE'\n", held = gap.replace("  FocusRequests", "    displayId=4, name='b ThorTunerFocus'\n  FocusRequests");
                  if (hasFocusWindow(gap, 4) || !hasFocusWindow(gap, 0) || guardFocused(gap) || !hasFocusWindow(held, 4) || !guardFocused(held) || guardFocused("")) throw new RuntimeException("focus guard"); System.out.println("focus guard ok"); }
                { double[] dark = hdrScene(new double[]{0.15, 0.04, 0.5, 0.2}, 2), bright = hdrScene(new double[]{0.8, 0.2, 0.02, 0.2}, 2), flat = hdrScene(new double[]{0.4, 0, 0.1, 0.6}, 2);
                  float[] mt = hdrMat(0.05, 1.0); double p0 = hdrPivot(1.45, 0.12);
                  boolean ok = Math.abs(dark[0] - 1.45) < 1e-6 && bright[0] < 0.95 && Math.abs(flat[0] - 1) < 0.02 /* dark+highlights up, bright scene ABL, nothing to lift = reference */
                    && dark[1] > flat[1] && flat[1] > 0 && bright[2] < dark[2] && flat[3] < dark[3] /* deeper blacks in dark scenes, less gain where whites would clip, less colour for vivid */
                    && Math.abs(1.45 * (0.12 - p0) / (1 - p0) - 0.12) < 1e-9 && hdrPivot(1, 0.12) == 0 && hdrMat(0, 1) == null && Math.abs(mt[0] * 0.05f + mt[3]) < 1e-6 && Math.abs(mt[0] + mt[3] - 1) < 1e-6;
                  double[] st = hdrStats(new int[]{0xFFFFFFFF, 0xFF000000, 0xFF000000, 0xFF000000}, 2, 2);
                  if (!ok || Math.abs(st[0] - 1) > 1e-9 || st[1] != 1) throw new RuntimeException("hdr v2 " + Arrays.toString(dark) + Arrays.toString(bright) + Arrays.toString(flat)); System.out.println("hdr v2 ok"); }
                { // v5.7 scene director: lamp in the dark pops, night scene darker, all-white scene dimmed with no 'highlights', boost capped by the pivot
                  double[] lamp = hdrScene(new double[]{0.18, 0.03, 0.4, 0.2, 0.12, 0.95}, 2), night = hdrScene(new double[]{0.08, 0, 0.8, 0.2, 0.06, 0.15}, 2),
                    snow = hdrScene(new double[]{0.85, 0.6, 0, 0.1, 0.88, 0.95}, 2), mid = hdrScene(new double[]{0.4, 0, 0.1, 0.3, 0.4, 0.6}, 2);
                  int[] px = new int[200]; for (int k = 0; k < px.length; k++) px[k] = k % 10 == 0 ? 0xFFFFFFFF : 0xFF202020; double[] hs = hdrStats(px, 20, 10);
                  double rc = hdrRcap(0.3, 0.09); Properties uh0 = user; String ho;
                  try { user = new Properties(); user.setProperty("a.hdr", "off"); user.setProperty("b.hdr", "xyz"); ho = hdrOf("a") + hdrOf("b") + hdrOf("c") + hdrOf(null); } finally { user = uh0; }
                  boolean ok = lamp[5] > 0.9 && lamp[0] > 1.3 && Math.abs(lamp[4] - 0.108) < 1e-9 /* lamp: highlights up, pivot at the scene's body */
                    && night[5] == 0 && night[0] < 0.95 && night[1] > lamp[1] * 1.5 /* night, nothing bright: darker, deeper blacks */
                    && snow[5] == 0 && snow[0] < 0.91 && snow[3] < lv(HDRS, 2) * 0.7 /* all white: no pop, ABL, less colour */ && mid[5] == 0 && Math.abs(mid[0] - 1) < 0.02
                    && Math.abs(hdrPivot(rc, 0.3) - 0.09) < 1e-9 && hdrRcap(0.05, 0.09) == 1 && rc > 1.25 && rc < 1.35
                    && Math.abs(lv(HDRR, 2.5) - 1.575) < 1e-9 && lv(HDRR, 1) == 1.25 && Math.abs(lv(HDRR, 3) - 1.7) < 1e-9 && autoLv(0.1) == 3 && autoLv(0.9) == 1.5
                    && Math.abs(hs[4] - 34 / 255.0) < 1e-9 && Math.abs(hs[5] - 254 / 255.0) < 1e-9 && "offoffoffoff".equals(ho);
                  if (!ok) throw new RuntimeException("hdr scenes " + Arrays.toString(lamp) + Arrays.toString(night) + Arrays.toString(snow) + Arrays.toString(hs) + rc + ho); System.out.println("hdr scenes ok"); }
            }
            if (v[0] != null) System.out.println("uses bottom: " + usesOtherDisplay(v[0]));
            return;
        }
        // test of the restart watch without restarting Android: `ThorGov syswatch storaged`, then kill that service: exit code 5
        if (a.length == 2 && a[0].equals("syswatch")) { watchSystem(a[1]); System.out.println("watching " + a[1]); Thread.sleep(20000); System.exit(1); }
        // one daemon only: two (an old no-Magisk autostart left after moving to Magisk, an orphan whose restart loop was killed) fight over
        // every clock, Hz and panel. The kernel drops the lock when the process dies, so a crash never blocks the next start. Exit 3 = tt.sh's loop stops
        try { instLock = new RandomAccessFile("/dev/tt_gov.lock", "rw").getChannel().tryLock(); if (instLock == null) { System.err.println("ThorGov: another daemon holds /dev/tt_gov.lock, exiting"); System.exit(3); } }
        catch (IOException e) { log("instance lock unavailable (" + e + "): starting anyway"); }
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Constructor<?> c = at.getDeclaredConstructor(); c.setAccessible(true);
        Object thread = c.newInstance();
        Field f = at.getDeclaredField("sCurrentActivityThread"); f.setAccessible(true); f.set(null, thread);
        ctx = at.getMethod("getSystemContext").invoke(thread);
        ui = new Handler(Looper.getMainLooper());
        watchSystem("activity");
        try { init(); } catch (Unsupported u) { log("unsupported hardware, governor stopped: " + u.getMessage()); System.err.println("ThorGov: " + u.getMessage()); System.exit(4); } // tt.sh _gov stops on 4
        log("start: " + capStr() + " baseHz=" + baseHz); wifiLow(false);
        watchHome();
        removeBlankTask(); // a black bottom screen left over from a previous daemon
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            exiting = true; // the ctl thread keeps running during hooks: its next applyCaps(false) must not put the game's caps back
            synchronized (capLock) { if (clocksOwned || odinHigh) releaseClocks(); }
            if (fanOwned || fanSmart) releaseFan();
            ibRestore();
            if (state.getProperty("pad") != null) padWrite((int) num(state.getProperty("pad"), 1));
            if (curHz != baseHz && on("gov_hz")) setHz(baseHz);
            log("stop");
        }));
        Thread ctl = new Thread(() -> {
            while (true) {
                try { tick(); } catch (Throwable e) { log("tick error: " + e + where(e)); }
                lastTick = System.nanoTime() / 1000000; // monotonic: stops in deep sleep, as the threads do
                synchronized (ctlWake) { try { if (!ctlWoken) ctlWake.wait(sPkg != null ? 250 : lastScreen ? 1000 : 2000); } catch (InterruptedException e) { return; } ctlWoken = false; }
            }
        }, "ctl");
        ctl.start(); watchTasks();
        Thread amb = new Thread(ThorGov::ambientLoop, "ambient"); amb.setDaemon(true); amb.setPriority(Thread.MIN_PRIORITY); amb.start();
        Thread hdr = new Thread(ThorGov::hdrLoop, "hdr"); hdr.setDaemon(true); hdr.setPriority(Thread.MIN_PRIORITY); hdr.start();
        Thread rp = new Thread(ThorGov::replayLoop, "replay"); rp.setDaemon(true); rp.setPriority(Thread.MIN_PRIORITY); rp.start();
        Thread tb = new Thread(ThorGov::turboLoop, "turbo"); tb.setDaemon(true); tb.start();
        // watchdog: a stuck binder dump must not freeze the clocks; tt.sh _gov restarts us
        ui.postDelayed(new Runnable() { public void run() {
            if (lastTick > 0 && System.nanoTime() / 1000000 - lastTick > 30000) { stalled = true; log("watchdog: control loop stuck, exiting"); System.exit(2); }
            ui.postDelayed(this, 5000);
        } }, 5000);
        // an exception in a UI callback (draw, animator) used to kill the whole daemon mid pause (SIGKILL, game left frozen): log it and keep looping
        long[] uiErr = new long[2]; // {window start ms, count}
        for (;;) try { Looper.loop(); } catch (Throwable t) {
            java.io.StringWriter w = new java.io.StringWriter(); t.printStackTrace(new java.io.PrintWriter(w)); log("ui thread error (kept running): " + w);
            long n = System.currentTimeMillis(); if (n - uiErr[0] > 10000) { uiErr[0] = n; uiErr[1] = 0; } if (++uiErr[1] > 5) throw t; } // a loop of errors: let tt.sh restart us
    }
}
