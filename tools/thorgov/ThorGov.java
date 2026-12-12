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
    static final String M = "/data/adb/modules/thor_tuner", D = "/data/adb/thor_tuner";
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
    static synchronized String readSys(String p) {
        for (int tries = 0; tries < 2; tries++) {
            RandomAccessFile f = fds.get(p);
            try {
                if (f == null) { f = new RandomAccessFile(p, "r"); fds.put(p, f); }
                f.seek(0); int n = 0;
                for (int r; (r = f.read(rbuf, n, rbuf.length - n)) > 0; ) { n += r; if (n == rbuf.length) rbuf = Arrays.copyOf(rbuf, n * 2); }
                return new String(rbuf, 0, n, "ISO-8859-1");
            } catch (Exception e) { fds.remove(p); try { if (f != null) f.close(); } catch (Exception x) { } }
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
    static boolean write0(String p, Object v) { try (FileOutputStream o = new FileOutputStream(p)) { o.write(String.valueOf(v).getBytes()); return true; } catch (Exception e) { return false; } }
    // tuner apps (ClusterTune) chmod cpufreq files read-only to pin their values: give the write bit back and retry
    static boolean write(String p, Object v) { if (write0(p, v)) return true; if (!p.startsWith("/sys/")) return false; sh("chmod 664 '" + p + "'"); return write0(p, v); }
    static String sh(String cmd) {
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
    static final Map<String, String> cfg = new HashMap<>();
    static long cfgStamp = -1;
    static void loadCfg() {
        File a = new File(M + "/config.default"), b = new File(D + "/config.prop");
        long st = a.lastModified() * 31 + b.lastModified();
        if (st == cfgStamp) return;
        cfgStamp = st; cfg.clear();
        for (File f : new File[]{a, b}) for (String l : lines(f.getPath())) { int i = l.indexOf('='); if (i > 0 && !l.startsWith("#")) cfg.put(l.substring(0, i).trim(), l.substring(i + 1).trim()); }
    }
    static boolean on(String k) { return "1".equals(cfg.get(k)); }
    static int ci(String k, int def) { return (int) num(cfg.getOrDefault(k, ""), def); }

    static Properties props(String p) { Properties x = new Properties(); try (FileInputStream in = new FileInputStream(p)) { x.load(in); } catch (Exception e) {} return x; }
    static void save(Properties x, String p) { if (testing && p.startsWith(D + "/")) return; // the self-test is a second process: saving its copies clobbered the live daemon's state (the heat-dim brightness note -> top screen left at 40%) and learned clocks
        try (FileOutputStream o = new FileOutputStream(p + ".tmp")) { x.store(o, null); } catch (Exception e) { return; } new File(p + ".tmp").renameTo(new File(p)); }

    // ---------------- binder services (hidden APIs through reflection; app_process has no hidden-API limits)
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
    static final String DD = "com.droiddeck.launcher", DD_LAYER = "droiddeck_wayland_game#"; // DroidDeck games draw in this package-less layer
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
        String id = GN.equals(pkg) ? gnGame() : GH.equals(pkg) ? ghGame() : null;
        if (id == null && !GN.equals(pkg)) try { Object td = c.getField("taskDescription").get(t); Object l = td == null ? null : td.getClass().getMethod("getLabel").invoke(td); if (l != null && !l.toString().trim().isEmpty() && !l.toString().equals(appName(pkg))) id = l.toString(); } catch (Throwable e) { }
        if (id == null) try { Object in = c.getField("baseIntent").get(t); Object d = in == null ? null : in.getClass().getMethod("getDataString").invoke(in); if (d != null) { String u = d.toString(); id = u.substring(u.lastIndexOf('/') + 1); try { id = java.net.URLDecoder.decode(id, "UTF-8"); String n = id.substring(id.lastIndexOf('/') + 1); idTitle = n.substring(n.lastIndexOf(':') + 1); id = id.substring(id.lastIndexOf('/') + 1).substring(id.lastIndexOf(':') + 1); } catch (Throwable e) { } } } catch (Throwable e) { }
        if (id == null) try { Object in = c.getField("baseIntent").get(t); // Dolphin: the ROM path rides in an extra
            Object x = in == null ? null : in.getClass().getMethod("getStringExtra", String.class).invoke(in, "AutoStartFile");
            if (x == null && in != null) { Object a = in.getClass().getMethod("getStringArrayExtra", String.class).invoke(in, "AutoStartFiles"); if (a instanceof String[] && ((String[]) a).length > 0) x = ((String[]) a)[0]; }
            if (x != null) { String u = x.toString(); id = u.substring(u.lastIndexOf('/') + 1); }
        } catch (Throwable e) { }
        if (id == null) id = romFd(pkg);
        if (id == null && emuLog(pkg)) id = elGame; // started from the emulator's own menu: no intent data, its log names the game
        if (id == null) return null;
        id = id.replaceAll("[^A-Za-z0-9._ -]", "").trim(); if (id.length() > 48) id = id.substring(0, 48);
        return id.isEmpty() ? null : id;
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
        long now = System.currentTimeMillis(); Long seen = fgSeen.get(pid); if (seen == null) fgSeen.put(pid, seen = now);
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
    static String hzPref(String key) { return key.contains("#fg") ? "120" : user.getProperty(key + ".hz"); } // frame generation: always 120 Hz
    static String[] visibleTop() {
        String[] r = new String[2];
        try {
            if (atm == null) atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            if (getTasksM == null) {
                for (Method m : atm.getClass().getMethods()) if (m.getName().equals("getTasks")) getTasksM = m;
                Class<?>[] pt = getTasksM.getParameterTypes(); getTasksA = new Object[pt.length];
                for (int i = 0; i < pt.length; i++) getTasksA[i] = pt[i] == int.class ? (Object) (i == 0 ? 20 : -1) : (Object) false; // (maxNum, .., .., displayId=-1 all)
            }
            for (Object t : (List<?>) getTasksM.invoke(atm, getTasksA)) {
                Class<?> c = t.getClass();
                if (!c.getField("isVisible").getBoolean(t)) continue;
                int disp = c.getField("displayId").getInt(t);
                Object comp = c.getField("topActivity").get(t);
                if (comp == null) continue;
                String pkg = (String) comp.getClass().getMethod("getPackageName").invoke(comp);
                int slot = disp == 0 ? 0 : 1;
                if (r[slot] == null) { r[slot] = pkg; if (slot == 0) { topTaskId = c.getField("taskId").getInt(t); topGame = isHome(pkg) ? null : gameId(t, c, pkg); topTitle = topGame == null ? null : idTitle; } } // most recent first; home/launcher has no game
            }
        } catch (Throwable e) { }
        return r;
    }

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
    static int[] window(long[] t, long now, int target) {
        if (t == null) return new int[]{0, 0};
        int fps = 0, jank = 0; long lim = (long) (1.5e9 / Math.max(1, target)), prev = 0;
        for (long x : t) {
            if (x > now - 1_000_000_000L && x <= now + 50_000_000L) { fps++; if (prev > 0 && x - prev > lim) jank++; }
            prev = x;
        }
        return new int[]{fps, jank};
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
        int heavyLvl = Integer.MIN_VALUE, lightLvl = Integer.MIN_VALUE; // scene profiles: lowest levels that held fps in demanding areas / elsewhere
        // core parking (Qualcomm core_ctl pauses cores; the scheduler stops using them): park = cores paused, a step below the lowest clock
        String cc; int park, maxPark, ccMin0, parkWritten = -1;
        int parkEff() { return on("core_park") && !noPark() ? park : 0; }
        int ceil() { return Math.min(Math.min(tceil, pceil), "cool".equals(domMode(this)) ? coolIdx() : 999); } // heat ceiling, power limit and Thor Manager's Cool together
        int coolI = -1;
        double obsF, obsPrev; long obsAt; // highest clock it really ran at (avg per sample) this 30 s window and the last: what the game needs
        void obs(double fr, long ms) { if (ms - obsAt >= 30000) { obsPrev = obsAt == 0 ? fr * 99 : obsF; obsF = 0; obsAt = ms; } obsF = Math.max(obsF, fr); }
        double ran() { return Math.max(obsF, obsPrev); }
        int coolIdx() { if (coolI < 0) { coolI = 0; for (int k = 0; k <= top; k++) if (f[k] <= f[top] * 0.65) coolI = k; } return coolI; } // Cool = at most ~65% of the top clock
        boolean pinned() { return "max".equals(domMode(this)); }
        int effCap() { return Math.min(cap, ceil()); }
        long mhz() { return f[effCap()] / (gpu ? 1000000 : 1000); }
        int idxAtLeast(long hz) { for (int i = 0; i <= top; i++) if (f[i] >= hz) return i; return top; }
    }
    static final List<Dom> doms = new ArrayList<>();
    static Dom gpuDom;
    static void initDoms() {
        for (int p : new int[]{0, 3, 7}) {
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
        String[] gs = read(KGSL + "gpu_available_frequencies").trim().split("\\s+"); // descending = pwrlevel order
        g.f = new long[gs.length];
        for (int i = 0; i < gs.length; i++) g.f[gs.length - 1 - i] = Long.parseLong(gs[i]);
        g.top = g.cap = g.tceil = g.f.length - 1; doms.add(g); gpuDom = g;
    }
    // write caps + lowest floors. pservice re-applies its mode's limits every 10 s (max to full, mins up to 1.8 GHz, GPU
    // max_pwrlevel 0), so the caps also go where it never writes: msm_performance cpu_max_freq (the kernel takes the lowest
    // max request) and kgsl thermal_pwrlevel (beats max_pwrlevel). Its raised mins are read back every tick and undone.
    static int gpuThWritten = -1;
    static void applyCaps(boolean force) {
        long now = System.currentTimeMillis();
        for (Dom d : doms) {
            int c = d.effCap();
            // in a game the big core's ceiling is never below the mid cores' clock: a ceiling costs nothing while idle, but a
            // big core slower than mid is one the scheduler never moves a heavy frame onto (so its load reads 0 and it never
            // gets raised). Measured: Warframe hitched 3-6/min with big held at 595 MHz vs ~1.5 at max clocks
            if (sPkg != null && d.name.equals("cpu7") && doms.size() > 1) { Dom m = doms.get(1); c = Math.max(c, Math.min(d.ceil(), d.idxAtLeast(m.f[m.effCap()]))); }
            int lv = d.f.length - 1 - c;
            // minimum clock: Performance: Max pins it at the cap (as Odin's Max mode does: nothing ramps); with gov_floor a domain
            // doing work in a game keeps a floor 2 steps under its cap, so a frame doesn't start from idle (measured: the ramp, not
            // the cap, was Warframe's remaining hitches: max caps with idle minimums 5-7/min vs pinned 2-3/min)
            int mi = !d.gpu && boosting() && !standby ? c : sPkg == null ? 0 : perfMax || d.pinned() ? c : on("gov_floor") && d.util >= 0.3 ? Math.max(0, c - 2) : 0, mlv = d.f.length - 1 - mi;
            String p = d.gpu ? null : CPUF + d.cpus[0];
            boolean off = d.gpu ? num(read(KGSL + "min_pwrlevel"), -1) != mlv || num(read(KGSL + "max_pwrlevel"), -1) != lv
                                : num(read(p + "/scaling_min_freq"), -1) != d.f[mi] || num(read(p + "/scaling_max_freq"), -1) > d.f[c];
            // lowered by someone else (pservice, thermal QoS): put back at most every 3 s; untouched and unparked: no blind rewrite
            boolean low = !d.gpu && num(read(p + "/scaling_max_freq"), -1) < d.f[c];
            if (!force && !off && d.prev == -2 && (now - d.lastWrite < 3000 || !low && d.parkEff() == 0)) continue;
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
        }
        if (clocksOwned && num(read(DDR), 0) != 547000) write(DDR, 547000); // pservice re-pins it after boot
        int dl = perfMax && sPkg != null ? DDR_F.length - 1 : ddrLvl; // Performance: Max also holds the memory clock at its top
        if (clocksOwned && num(read(DDR_BW), 0) != DDR_F[dl]) write(DDR_BW, DDR_F[dl]); // memory clock floor (lag fallback)
        // the perf HAL's boost floors (mid held at 1536 MHz) keep clocks up under our caps: drop them
        String mn = clocksOwned ? read(MSM_MIN) : null;
        if (mn != null && mn.matches("(?s).*:[1-9].*")) write(MSM_MIN, "0:0 1:0 2:0 3:0 4:0 5:0 6:0 7:0");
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
            d.util = mx * avgF / d.f[d.effCap()]; d.obs(avgF, System.currentTimeMillis());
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
    static Properties learn, state, user = new Properties();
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
        learn = props(D + "/gov_learn.prop"); user = props(D + "/gov_user.prop");
    }
    // the rate for this game: your Thor Manager game-settings choice, else the Thor Tuner list, else the system rate untouched
    // (never a rate of its own: old learned .hz values and the 60 default switched games the user never set)
    static int wantHz() { String m = hzSrc(sKey, sPkg); hzMode = "default".equals(m) ? "auto" : m; return "auto".equals(hzMode) ? 60 : hzOf(sKey, sPkg); } // no setting = Auto (starts at 60)
    static String hzSrc(String key, String pkg) { String f = pkg == null || !"off".equals(fgRun(pkg)) ? null : user.getProperty(pkg + ".fps"); if ("40".equals(f) || "30".equals(f)) return "cap"; return hzSrc0(key, pkg); } // 30 fps = 60 Hz, 40 fps = 120 Hz
    static String hzSrc0(String key, String pkg) { String u = hzPref(key), f = forced.get(pkg); return "auto".equals(u) ? "auto" : "120".equals(u) || "60".equals(u) ? "set" : "120".equals(f) || "60".equals(f) ? "forced" : "default"; }
    // an app you gave a Hz in Thor Manager / gov_hz.txt: held as a session (Hz + fps shown) even in still menus
    static boolean held(String key, String pkg) { return pkg != null && !"default".equals(hzSrc(key, pkg)); }
    static int idleHz(String top) { return top != null && (hands.contains(top) || "auto".equals(hzSrc(keyOf(top), top)) || "default".equals(hzSrc(keyOf(top), top)) && known(top)) ? curHz : top == null || isHome(top) ? baseHz : hzOf(keyOf(top), top); } // no session: the top app's Hz, not a flip to base
    static int hzOf(String key, String pkg) { String m = hzSrc(key, pkg); if ("cap".equals(m)) return "40".equals(user.getProperty(pkg + ".fps")) ? 120 : 60; if ("auto".equals(m)) return 60; if ("default".equals(m)) return baseHz; String v = "set".equals(m) ? hzPref(key) : forced.get(pkg); return "120".equals(v) ? 120 : 60; }
    static volatile int reqHz; static volatile String[] reqCfg; static boolean perfMax; static volatile String reqRestart; // Thor Manager taps, done off the UI thread
    static final String[] RES = {"1080", "720", "540", "324"}, RES_F = {"", "0.65", "0.5", "0.3"}; // Android takes 0.3-0.9 in 0.05 steps only
    static final int AUTO = 1; // reqHz/userHz value for Auto
    // Thor Manager sliders (game settings tab): top screen brightness (system screen_brightness 0-255, manual mode) and media
    // volume (STREAM_MUSIC). Set from the touch thread, applied in tick() so binder/shell calls never block the UI.
    static volatile int reqBri = -1, reqVol = -1, reqSat = -1;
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
        boolean any = false; for (String k : SLK) any |= user.getProperty(pkg + "." + k) != null; if (!any) return;
        for (int i = 0; i < 3; i++) { long v = num(user.getProperty(pkg + "." + SLK[i]), -1); if (v >= 0) try { slApply(i, (int) v); } catch (Throwable t) { log(SLK[i] + " restore: " + t); } }
        log(pkg + " screen/sound: " + user.getProperty(pkg + ".bri", "-") + " bri, " + user.getProperty(pkg + ".vol", "-") + " vol, " + user.getProperty(pkg + ".sat", "-") + "% sat");
    }
    static void slEnd(String pkg) {
        if (preVals == null) return;
        for (int i = 0; i < 3; i++) { long v = num(preVals[i], -1); if (v >= 0 && user.getProperty(pkg + "." + SLK[i]) != null) try { slApply(i, (int) v); } catch (Throwable t) { log(SLK[i] + " restore: " + t); } }
        if (preBriMode != null && !preBriMode.equals(getSys("screen_brightness_mode")) && user.getProperty(pkg + ".bri") != null) putSys("screen_brightness_mode", preBriMode);
        preVals = null; preBriMode = null;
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
    static final String KEYS_IME = "dev.claude.thortuner/.KeysIme"; static int keysFixes; static long keysFixAt;
    static String getSec(String k) {
        try { String v = setting("GET_secure", k, null); return v == null ? "" : v; }
        catch (Throwable e) { setCall = null; return sh("settings get secure " + k).trim(); }
    }
    static void keysGuard() {
        try {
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
    // bottom screen brightness (user 2026-12-12): Android has no setting for it, so the panel is driven directly (panel1 0-4095, the same
    // linear scale screen_brightness 1-255 maps to). gov_user <pkg>.bbri (in a game) / bbri (no game); brij=1 joins it to the top slider;
    // bria=1 = Auto: both screens come down gently as the Thor heats up (from limit-14 C to 60% at limit-4), before the hard heat dim.
    // Thor Manager's own dim (BL_LOW) still wins while it is dimmed; it lights back up to this value.
    static volatile int reqBot = -1; static int briC = -1; static long briCAt, botPre = -1;
    static String bset(String k) { String g = sPkg != null ? user.getProperty(sPkg + "." + k) : null; return g != null ? g : user.getProperty(k); }
    static String bkey(String k) { return sPkg != null ? sPkg + "." + k : k; }
    static int briCached() { long n = System.currentTimeMillis(); if (briC < 0 || n - briCAt > 1000) { briC = briGet(); briCAt = n; } return briC; }
    static long toRaw(int v) { return Math.max(BL_LOW + 1, Math.min(4095, Math.round(v * 4095 / 255.0))); }
    static long botRaw() { if (testing) return -1; if ("1".equals(bset("brij"))) { int b = briCached(); return b > 0 ? toRaw(b) : -1; } long v = num(bset("bbri"), -1); return v > 0 ? toRaw((int) v) : -1; }
    static int botLevel() { long r = botRaw(); if (r > 0) return (int) Math.round(r * 255 / 4095.0); long c = num(read(BL1), -1); return c > BL_LOW ? (int) Math.round(c * 255 / 4095.0) : -1; } // 1-255 for the slider
    static int ledPct() { try { return (int) Math.round(Double.parseDouble(String.valueOf(getSys(LED)).trim()) * 100); } catch (Exception e) { return 100; } } // the app's stick brightness, 0-100
    static String lbDefault(String pkg) { return user.getProperty(pkg + ".ledbri") != null ? "off" : String.valueOf(ledPct()); } // Default pill: back to the app's brightness, or start a per-game value from it
    static double autoDim() { if (!"1".equals(bset("bria"))) return 1; int lim = Math.max(60, Math.min(85, ci("temp_limit", 85))); return autoK(temp, lim); }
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
    static final String[] FL = {"Off", "Vivid", "CRT", "Aperture", "Shadow mask", "Soft CRT", "Scanlines", "VHS", "LCD grid", "Dot matrix",
        "Game Boy", "GB Pocket", "GB Light", "GBA colour", "DS colour", "PSP colour", "Film", "Warm", "B&W", "Sepia"};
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
    static void fltColour(float[] a) { // SurfaceFlinger takes a column-major mat4 (out = M x (r,g,b,1)); n = 0 = identity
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
    static synchronized void colourApply() {
        float[] mx = sbWins.isEmpty() && !standby ? colourNow() : null;
        if (mx == null && !colourSet) return;
        fltColour(mx); boolean was = colourSet; colourSet = mx != null;
        if (was != colourSet) { if (colourSet) state.setProperty("flt", "1"); else state.remove("flt"); save(state, D + "/gov.state"); }
    }
    static float[] colourNow() { // filter, then Adaptive HDR's colour (saturation) and black point
        float[] f = fltMat(fltOn); for (float[] x : new float[][]{hdrS > 0.004 ? sat((float) (1 + hdrS)) : null, hdrMat(hdrP)}) if (x != null) f = f == null ? x : m(x, f);
        return f;
    }
    // HDR black point: v -> (v - p) / (1 - p). White stays, shadows go deeper: no fog from the raised panel or a highlight's glow
    static float[] hdrMat(double p) { if (p < 0.002) return null; float a = (float) (1 / (1 - p)); return diag(a, a, a, 1 - a); }

    // ---------------- Adaptive HDR (user 2026-12-11; was "HDR boost"), per game gov_user.prop <pkg>.hdr = off|low|med|high, Thor Manager > Picture.
    // Local "inverse dimming" on the AMOLED top screen: the panel is driven up to R x your brightness (auto headroom: if you are already
    // near max, the game's normal picture is brought down a little instead) and a smooth 32x18 black mask (bilinear-scaled overlay,
    // composited by the display hardware) takes every normal area back down to your brightness. Areas holding highlights (fire,
    // lights, sky, sparks) lose their mask, so they really are up to R x brighter: per-area, not a whole-screen curve.
    // 12 Hz: capture 64x36 -> per cell peak -> gain, attack ~0.1 s, release ~0.3 s. Big bright areas are limited (like ABL on real HDR
    // screens). The panel level only ramps (~1 s) when HDR starts/stops, so nothing pumps. Off when hot, in standby, outside the game.
    static final String[] HDRN = {"off", "low", "med", "high"}, HDRL = {"Off", "Low", "Medium", "High"}; static final double[] HDRG = {1, 1.8, 2.6, 3.5}, HDRP = {0, 0.02, 0.025, 0.03}, HDRD = {1, 0.8, 0.7, 0.6}, HDRS = {0, 0.1, 0.15, 0.2}; // peak, black point, darkest area level, colour
    static final int MW = 128, MH = 72; static final double MG = 2.2; // shortcut: MG assumes the overlay blends in gamma-encoded space (HWC); tune if midtones shift
    static volatile String hdrOn = "off"; static volatile String[] reqHdr; static volatile double hdrRho = 1, hdrEff = 1, hdrR = 1;
    static double hdrT; static volatile double hdrP, hdrS; static final float[] hdrA = new float[MW * MH]; static volatile View hdrView; static WindowManager hdrWm; static android.graphics.Bitmap hdrBm; static boolean hdrBroken;
    static double[] hdrPlan(double base, double rMax) { // {panel / your brightness, game white / your brightness} at full effect
        // game white rises with your brightness all the way (the old min(base, cap) froze it above ~1/3 brightness: the slider "did nothing"
        // with HDR on, user 2026-12-12); at full brightness it still keeps 80% of the headroom
        double w = base / (1 + (rMax - 1) * 0.8 * base / 4095), pn = Math.min(4095, w * rMax);
        return new double[]{pn / base, w / base};
    }
    static double maskA(double g, double w, double rho) { return 1 - Math.pow(Math.min(1, g * w / rho), 1 / MG); } // light = panel x (1-a)^MG
    // one area's light vs your brightness: highlights up to R (r = 0..1 how bright), dark areas down to dMin (local contrast, no fog)
    static double hdrGain(double peak, double R, double abl, double dMin) {
        double t = Math.max(0, Math.min(1, (0.4 - peak) / 0.28)), dk = t * t * (3 - 2 * t);
        return 1 + (R - 1) * abl * hiliteW(peak) - (1 - dMin) * dk;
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
    static volatile Handler hdrUi; // the mask window has its own looper: never queued behind Thor Manager's drawing on the main one
    static void hdrLoop() {
        Thread lt = new Thread(() -> { Looper.prepare(); hdrUi = new Handler(Looper.myLooper()); Looper.loop(); }, "hdrui"); lt.setDaemon(true); lt.start();
        float[] tg = new float[MW * MH];
        while (true) try {
            int i = Arrays.asList(HDRN).indexOf(hdrOn);
            boolean act = ctx != null && scrOn && !standby && sbWins.isEmpty() && (sPkg != null || lookPkg != null) && i > 0 && !hdrBroken && heatDim >= 1 && temp < ci("temp_limit", 80) - 8;
            if (!act && hdrT <= 0) { if (hdrView != null && hdrUi != null) hdrUi.post(() -> hdrWindow(false)); if (hdrP != 0 || hdrS != 0) { hdrP = 0; hdrS = 0; colourApply(); } Arrays.fill(hdrA, 0); hdrR = 1; Thread.sleep(300); continue; }
            if (hdrView == null) { if (act && hdrUi != null) hdrUi.post(() -> hdrWindow(true)); else hdrT = 0; Thread.sleep(150); continue; }
            long t0 = System.currentTimeMillis();
            hdrT = act ? Math.min(1, hdrT + 0.08) : Math.max(0, hdrT - 0.2); // ~1 s in, ~0.4 s out; panel and mask move together in small steps
            double base = blB[0] > 0 ? blB[0] : num(read(BL0), 2000); if (base <= 0) { Thread.sleep(300); continue; }
            double[] pl = hdrPlan(base, HDRG[Math.max(1, i)]); double w = 1 + (pl[1] - 1) * hdrT;
            hdrRho = 1 + (pl[0] - 1) * hdrT; dimPanel(0, BL0);
            double pw = HDRP[Math.max(1, i)] * hdrT; if (Math.abs(pw - hdrP) > 0.001 || pw == 0 && hdrP != 0) { hdrP = pw; colourApply(); } double rho = hdrEff, R = rho / w; hdrR = R; // rho as written (rounding, 4095)
            int[] px = act ? capture(0) : null; double area = 0, colr = 0;
            for (int c = 0; c < MW * MH; c++) {
                double pk = px == null ? 0.5 : 0; // no picture: neither boost nor darken
                if (px != null) for (int d = 0; d < 4; d++) { int q = px[(c / MW * 2 + d / 2) * MW * 2 + c % MW * 2 + d % 2], mx = Math.max(q >> 16 & 255, Math.max(q >> 8 & 255, q & 255)), mn = Math.min(q >> 16 & 255, Math.min(q >> 8 & 255, q & 255));
                    pk = Math.max(pk, mx / 255.0); if (d == 0) colr += (mx - mn) / 255.0; }
                tg[c] = (float) pk; area += hiliteW(pk);
            }
            // colour: dull scenes get more, already vivid ones less (no neon); eased, sent only when it moved (one binder call)
            double sT = act ? HDRS[Math.max(1, i)] * Math.max(0.3, Math.min(1, (0.45 - colr / (MW * MH)) / 0.3)) : 0, sN = hdrS + (sT * hdrT - hdrS) * 0.15;
            if (Math.abs(sN - hdrS) > 0.004 || sN < 0.004 && hdrS != 0) { hdrS = sN < 0.004 ? 0 : sN; colourApply(); }
            double abl = Math.max(0.3, Math.min(1, (0.45 - area / (MW * MH)) / 0.35)); // much of the screen bright: less boost each
            int[] out = new int[MW * MH];
            for (int y = 0; y < MH; y++) for (int x = 0; x < MW; x++) {
                int c = y * MW + x; // 15 px cells, bilinear between them: follows the highlight's own shape, no glow around it
                double a = maskA(hdrGain(tg[c], R, abl, 1 + (HDRD[Math.max(1, i)] - 1) * hdrT), w, rho); hdrA[c] = (float) a; out[c] = (int) Math.round(a * 255) << 24; /* no easing: a highlight that moved leaves no trailing glow (this line sat inside a comment until 2026-12-12: the mask was never drawn) */
            }
            hdrUi.post(() -> { View v = hdrView; if (v != null && hdrBm != null) { hdrBm.setPixels(out, 0, MW, 0, 0, MW, MH); v.invalidate(); } });
            // 30 Hz while there are highlights to follow, 8 Hz while there are none (or ramping out): light when nothing needs it
            Thread.sleep(Math.max(2, (area > 0.05 && act ? 66 : 250) - (System.currentTimeMillis() - t0)));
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
        if (hz == AUTO) { user.setProperty(sKey + ".hz", "auto"); save(user, D + "/gov_user.prop"); hzMode = "auto"; autoReset(System.currentTimeMillis()); learn.remove(sKey + ".t60"); save(learn, D + "/gov_learn.prop"); // picked Auto again: may try 120 once more
            changedAt = System.currentTimeMillis(); log(sKey + " set to Auto Hz in Thor Manager"); osd(appName(sPkg) + ": Auto Hz (saved for this game)"); return; }
        user.setProperty(sKey + ".hz", String.valueOf(hz)); save(user, D + "/gov_user.prop"); hzMode = "set";
        changedAt = System.currentTimeMillis(); log(sKey + " set to " + hz + " Hz in Thor Manager"); osd(appName(sPkg) + ": " + hz + " Hz (saved for this game)");
        if (hz != curHz) { setHz(hz); target = capT(hz); settle = 8; fpsHist.clear(); initCaps(sKey, hz); }
    }
    // Auto Hz (user 2026-12-07): 60 Hz while the game shows <= 60 fps (lower clocks), 120 only while it draws more.
    // At 60 Hz a game pinned at 60 can't show it wants more, so it is tried at 120 for ~4 s: 5 s after a loading dip
    // (menu -> match), else after autoWait, doubling on each failed try (15 s up to 60 s for games seen above 60, else 5 min)
    static long autoAt, autoWait; static boolean autoDip, autoProbe, autoTried;
    static void autoReset(long ms) { autoAt = ms; autoWait = 15000; autoDip = true; autoProbe = false; autoTried = false; }
    static int autoHz(long ms) { // the rate to switch to, 0 = stay
        int n = fpsHist.size(); if (ms - autoAt < 2500) return 0;
        if (curHz >= 120) {
            if (autoProbe) {
                if (n < 16) return 0; autoProbe = false; // last 2 s: all frames drawn at 120
                if (avgFps(8) >= 80) { learn.setProperty(sKey + ".t120", "1"); learn.remove(sKey + ".t60"); autoWait = 15000; return 0; }
                if (!"1".equals(learn.getProperty(sKey + ".t120"))) { // capped at 60: every later try would only blink the screens (Azahar's bottom, ben492)
                    learn.setProperty(sKey + ".t60", "1"); save(learn, D + "/gov_learn.prop"); log(sKey + " stays at 60 Hz this session (draws no more at 120)"); }
                autoWait = Math.min(autoWait * 2, "1".equals(learn.getProperty(sKey + ".t120")) ? 60000 : 300000); return 60;
            }
            int mx = 0, k = 0; for (Iterator<Integer> it = fpsHist.descendingIterator(); it.hasNext() && k < 32; k++) mx = Math.max(mx, it.next());
            if (n < 32 || ms - lastRaisedAt <= 6000) return 0; // 8 s seen, no clock raise still catching up
            double a = avgFps(32);
            if (a <= 63 && mx <= 66) { autoWait = 15000; return 60; } // menu / game cap at 60 or below: try again soon
            if (a < 72 && mx < 85) { autoWait = Math.min(autoWait * 2, 300000); return 60; } // can't get near 120 even with clocks: 60 is smoother
            return 0;
        }
        // drew no more at 120 before: one try per session (launch, or back after it stopped drawing, e.g. emulator settings), never mid-play
        if (autoTried && "1".equals(learn.getProperty(sKey + ".t60"))) return 0;
        if (n >= 4 && avgFps(4) < 45) autoDip = true; // loading / scene change: the next scene may run faster
        if (n >= 20 && avgFps(20) >= 57 && ms - autoAt >= (autoDip ? 5000 : autoWait)) { autoDip = false; autoProbe = autoTried = true; return 120; }
        return 0;
    }
    static void autoSwitch(int hz, long ms) {
        log(sKey + " auto " + curHz + " -> " + hz + " Hz" + (autoProbe ? " (trying 120)" : ""));
        setHz(hz); target = capT(hz); settle = 8; fpsHist.clear(); initCaps(sKey, hz); autoAt = changedAt = ms;
    }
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
    static String apiFor; static long fgHzAt;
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
    // on a game closing/restarting. So the write waits until windows settle: 1.5 s after the request, >= 3 s after the last write;
    // flip-flops collapse into one write. curHz is the wanted rate at once (the control loop's view).
    static volatile int hzWant = -1; static int hzSet = -1; static long hzReqAt, hzSetAt;
    static void setHz(int hz) {
        if (hz == curHz) return;
        curHz = hz; hzWant = hz; hzReqAt = System.currentTimeMillis();
        if (testing) hzWant = -1; // the self-test never writes the real refresh rate
    }
    static void applyHz(long ms) { // tick
        int hz = hzWant; if (hz < 0 || ms - hzReqAt < 1500 || ms - hzSetAt < 3000) return;
        hzWant = -1; if (hz == hzSet) return;
        String v = hz + ".0"; int was = hzSet > 0 ? hzSet : readHz();
        if (hz < was) { putSys("min_refresh_rate", v); putSys("peak_refresh_rate", v); } // never leave min above peak
        else { putSys("peak_refresh_rate", v); putSys("min_refresh_rate", v); }
        hzSet = hz; hzSetAt = ms;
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
        if (EMU.matcher(pkg).find()) { if (emuAudT == null) { emuAudT = new Thread(ThorGov::emuAudioLoop, "emuAudio"); emuAudT.setDaemon(true); emuAudT.start(); }
            if (learn.getProperty(pkg + ".emuaud") == null) { int n = 0; for (Object k : new ArrayList<>(learn.keySet())) { String ks = (String) k; if (ks.startsWith(pkg) && (ks.contains("@") || ks.contains(".jump.") || ks.endsWith(".oku"))) { learn.remove(ks); n++; } } // clocks it learned by fps alone were too low (melonDS prime 595 MHz): start over
                learn.setProperty(pkg + ".emuaud", "1"); save(learn, D + "/gov_learn.prop"); log(pkg + ": emulator clocks relearned with its sound as the lag signal (" + n + " old values cleared)"); } }
        fgNote(pkg); fgFinalAt = 0; sPkg = pkg; sKey = pkg.equals(vis[0]) ? keyOf(pkg) : pkg; sLayer = layer; sStart = System.currentTimeMillis();
        fpsHist.clear(); good = noGain = upTicks = 0; lastLowered = null; lastRaisedAt = holdUntil = raiseHold = soloUntil = 0; raised.clear(); lowAlso.clear(); hitchAt.clear(); jankStreak = 0; ddrLvl = 0; ddrUp = false; ddrBlock = 0; lightFails = 0; prevJank = 0;
        int hz = baseHz;
        if (on("gov_hz")) { hz = wantHz(); setHz(hz); } else hzMode = "base";
        autoReset(sStart);
        initCaps(sKey, hz); launchedCfg.put(pkg, cfgStr(pkg)); apiFor = null; perfMax = false;
        if (!pkg.equals(lookPkg)) { lookEnd(); try { slStart(pkg); } catch (Throwable t) { log("screen/sound: " + t); } lookPkg = pkg; } // same game again (key change, loading dip): its look never left
        hdrOn = user.getProperty(pkg + ".hdr", "off"); if (!user.getProperty(pkg + ".flt", "off").equals(fltOn)) fltSet(user.getProperty(pkg + ".flt", "off")); audioPreset(pkg);
        bound = num(learn.getProperty(sKey + ".bound"), 0) / 100.0; boundStr = boundName();
        String[] ok = learn.getProperty(sKey + ".oku", "").split(","), ht = learn.getProperty(sKey + ".heat", "").split(",");
        for (int i = 0; i < doms.size(); i++) {
            Dom d = doms.get(i);
            d.okU = i < ok.length ? okClamp(num(ok[i], 85) / 100.0) : 0.85;
            if (ht.length == doms.size()) d.tceil = (int) Math.max(d.top / 3, Math.min(d.top, num(ht[i], d.top) + 1));
        }
        if (ht.length == doms.size()) log(sKey + " starts at its learned heat ceilings " + capStr());
        sessCap = fpsCapOf(pkg); target = capT(curHz > 0 ? curHz : hz); settle = 8; sessWh = 0; sessDis = 0; // pause state belongs to the pause worker (forcing paused = false here left a frozen game)
        log("session " + sKey + " hz=" + curHz + " (" + hzMode + ") caps=" + capStr() + (searching ? " searching" : " saved"));
        osd(appName(pkg) + ": " + curHz + " Hz" + ("default".equals(hzMode) ? " (60/120 in Game settings)" : ""));
        if (!pkg.equals(appliedPkg) || sStart - appliedAt > 120000) { appliedPkg = pkg; appliedAt = sStart; banner("Settings applied for " + appName(pkg), applied(pkg), 0); } // once per launch, not on every restart in the same game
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
            String[] v = ps != null ? ps.split(",") : new String[0];
            for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); d.cap = pkg.contains("#fg") ? d.top : i < v.length ? Math.min(d.top, Math.max(d.top / 2, d.idxAtLeast(num(v[i], d.f[d.top])))) : Math.max(0, d.top - 2); }
            markDirty(); return; }
        searching = false; // these caps held this app before: keep them, only react to real drops or long light load
        String[] v = saved.split(",");
        int nd = doms.size();
        boolean allTop = true; for (int i = 0; i < nd && i < v.length; i++) if (num(v[i], 0) < doms.get(i).f[doms.get(i).top]) allTop = false;
        if (v.length <= 2 * nd + 1 || allTop) searching = true; // old format (pre 3.4) or never lowered: not a learned floor
        else if ("1".equals(v[2 * nd + 1].trim())) searching = true; // an unfinished search: carry on from where it got to
        for (int i = 0; i < doms.size() && i < v.length; i++) { Dom d = doms.get(i); d.cap = Math.min(d.top, d.idxAtLeast(num(v[i], d.f[d.top]))); }
        for (int i = 0, n = doms.size(); i < n && n + i < v.length; i++) { Dom d = doms.get(i); d.park = d.cap == 0 ? (int) Math.max(0, Math.min(d.maxPark, num(v[n + i], 0))) : 0; } // parked cores after the 4 clocks
        for (int i = 0, n = doms.size(); i < n && 2 * n + 2 + i < v.length; i++) { Dom d = doms.get(i); d.floorLvl = (int) num(v[2 * n + 2 + i], Integer.MIN_VALUE); d.floorRetry = System.currentTimeMillis() + 120000; } // floors after caps, parks, mask, flag; each retested 2 min in (old false floors heal)
        if (pkg.contains("#fg")) { for (Dom d : doms) { d.cap = d.top; d.park = 0; } searching = true; } // frame generation (user 2026-12-12): full clocks first, then down one step at a time to its learned floor
        markDirty();
    }
    static long savedAt;
    static void saveCaps() { // also every minute: app_process dies on SIGTERM without shutdown hooks
        if (sysClocks()) return; // System clocks: caps are just the tops, nothing learned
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
    static void memTune() {
        int mt = on("mem_tune") ? 1 : 0; if (mt == memTuned) return; memTuned = mt;
        write("/sys/kernel/mm/lru_gen/enabled", mt == 1 ? "y" : "n"); write("/proc/sys/vm/page-cluster", mt == 1 ? 0 : 1);
        log("memory: " + (mt == 1 ? "MGLRU on, zram read-ahead off" : "stock reclaim"));
    }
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
        if (moved.length() > 0) { log(sPkg + " priority: to background " + moved); saveDemoted(); osd('b', "Held back " + demoted.size() + " background app" + (demoted.size() == 1 ? "" : "s") + " so " + appName(sPkg) + " gets the CPU"); }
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
        if (lbCaps != null || boosting()) boostEnd("session end"); // nor the loading boost's full clocks
        prio(false, 0); ddrLvl = 0; ddrUp = false;
        saveCaps(); save(learn, D + "/gov_learn.prop"); // bound/okU/heat kept even when hot caps aren't
        log("end " + sPkg + " (" + why + ") caps=" + capStr() + " " + boundStr);
        synchronized (pauseLock) { wantPause = false; } if (paused) pauseGame(false); statsEnd();
        // the game's look (filter, HDR, sliders, speaker preset) stays until the app itself leaves (lookTick): a session restart in the
        // same game (key change, loading dip) used to drop the CRT filter for a second (user 2026-12-12)
        sPkg = sKey = sLayer = null; hzMode = "base"; wifiLow(false);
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
    static long sampledAt; // FPS/frame times are measured every tick, not only when control runs (launch boost, standby and pause skip it: the tile sat on "waiting for frames")
    static void sample(long now) {
        long[] pr = testFrames != null ? testFrames : presents(sLayer); frames = pr; lats = pr != null ? Arrays.copyOf(latTmp, latN) : null; // also Thor Manager's frame time graph
        int[] w = window(pr, now, target); fps = w[0]; jank = w[1]; sampledAt = now;
    }
    static void control0(long now) {
        long ms = testMs > 0 ? testMs : System.currentTimeMillis();
        sample(now);
        if (fps < 5 && held(sKey, sPkg) && testFrames == null) return; // still menu of a held game: show it, change no clocks
        if (ms < govQuietUntil) { prevJank = 0; defTicks = 0; hitchAt.clear(); good = 0; return; } // just thawed (standby, pause): its first frames hitch, not a lag
        fpsHist.addLast(fps); while (fpsHist.size() > 32) fpsHist.removeFirst();
        if (ms - savedAt > 60000) saveCaps();
        if (!on("gov")) { for (Dom d : doms) { d.cap = d.top; d.park = 0; } }
        if (settle > 0) { settle--; return; }

        boolean deficit = fps < target - Math.max(3, target * 0.1) || jank >= 3; // user 2026-12-08: odd stutters are fine, only a real fps drop or a stutter streak raises clocks
        // app runs faster than the target we settled on (e.g. menu 30 -> gameplay 60): follow it up
        if (fps > target + 3 && target < curHz) { if (++upTicks >= 8) { target = Math.min(capT(curHz), tierAbove(fps, curHz)); upTicks = 0; log(sPkg + " target up " + target); osd(appName(sPkg) + " now runs at " + target + " fps"); } } else upTicks = 0;

        if ("auto".equals(hzMode) && on("gov_hz")) { int h = autoHz(ms); if (h != 0) { autoSwitch(h, ms); return; } }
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
        if (!burst && !deficit && testFrames == null && ms - emuLagAt < 1500 && emuS()) burst = true; // emulator sound running dry: behind while fps reads 60
        if (deficit && ++defTicks < (fps < target * 0.7 ? 1 : fps < target * 0.8 ? 2 : 5) && !burst) return; // a big drop (< 70%): raise on the first 250 ms tick // a big drop: raise on the first 250 ms tick (was 2); small: 1 s (was 1.25) // one hitch: wait, neither good nor bad
        if (deficit || burst) {
            defTicks = 0; good = 0;
            if (rbAt > 0 && ms - rbAt < 10000 && rbPrime != null) { // the rebalance just taken caused it: back, not again for 10 min
                rbPrime.cap = rbPrimeCap; rbMid.cap = rbMidCap; rbMid.park = rbMidPark; rbAt = 0; rbKeep = 0; rbBlock = ms + (++rbFails >= 2 ? 600000 : 180000); markDirty(); settle = 4; // one lag can be the scene: 3 min, twice 10 min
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
            if (ms >= raiseHold && toHeavy(ms)) return; // a demanding area: straight to the clocks that held it last time
            if (ms - lastRaisedAt < 3000) return; // the last raise needs a moment to show
            // lowering comes first: a raise that didn't lift fps (menu, loading, network, a core busy at any clock) is taken back
            if (!raised.isEmpty() && !jankRaise && ms - lastRaisedAt < 12000 && fps <= fpsAtRaise + 2) { // (a raise for hitches can't lift fps: judged by hitches)
                StringBuilder n = new StringBuilder(); for (Dom d : raised) { d.okU = okClamp(d.okU + 0.02); n.append(n.length() > 0 ? "+" : "").append(d.name); }
                noHelp.addAll(raised); noHelpAt = ms; // next lag tries another domain first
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
            raised.clear(); for (Dom d : doms) if (d.util >= 0.85 && canRaise(d) && !noHelp.contains(d)) raised.add(d);
            // lag with a working cluster below a parked one: the heavy thread can only speed up on the faster cluster, so wake it at its top
            // (lowering finds its clock later). RotMG under FEX: thread spread over mid (56-77%), prime parked, 42-49 fps; prime on = 60 fps
            List<Dom> woke = new ArrayList<>();
            for (Dom b : doms) if (!b.gpu && b.util >= 0.5) {
                for (Dom d : doms) if (!d.gpu && d.cpus[0] > b.cpus[0] && d.parkEff() > 0 && !woke.contains(d) && !noHelp.contains(d)) { woke.add(d); if (!raised.contains(d)) raised.add(d); } }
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
        for (Dom d : raised) d.heavyLvl = Math.max(d.heavyLvl, d.lvl()); raised.clear();
        if (lastLowered != null && ms - lastLoweredAt > 8000) { // held: that step stays, remembered for this kind of scene
            jumpResult(true); boolean lt = lightScene(); lowAlso.add(lastLowered);
            for (Dom d : lowAlso) if (lt) d.lightLvl = d.lvl(); else d.heavyLvl = d.lvl();
            lastLowered = null; lowAlso.clear();
        }
        good = jank > 0 ? 0 : good + 1; // a missed frame: no step down right after it
        if (lightAt > 0 && ms - lightAt > 60000) lightFails = 0; // light clocks held a minute: they fit
        if (!sKey.contains("#fg") && !emuS() && lightScene() && fitsLight()) { // a light area: straight down to the clocks that held light areas before
            if (++lightTicks >= 8 && ms >= holdUntil && ms >= lightBlock) {
                for (Dom d : doms) if (d.lightLvl != Integer.MIN_VALUE && d.lvl() > d.lightLvl && !(d == rbMid && ms < rbKeep)) setLvl(d, d.lightLvl);
                lightTicks = 0; lightAt = ms; lastLowered = null; good = 0; settle = 4; markDirty();
                log(sKey + " light area: light clocks " + capStr()); return;
            }
        } else lightTicks = 0;
        if (rebalance(ms)) return;
        Dom pick = null, probe = null, busy = null; boolean unknown = false;
        for (Dom d : doms) {
            boolean canLower = !d.pinned() && (d.cap > 0 || on("core_park") && !noPark() && d.park < d.maxPark);
            if (!canLower || d == rbMid && ms < rbKeep && d.lvl() <= d.floorLvl) continue;
            if (d.floorLvl == Integer.MIN_VALUE) unknown = true;
            // a busy domain with fps held: its load doesn't show headroom (engines spin a core at 100% at any clock), only fps does
            if (emuS() && (d.util >= 0.85 || emuHot(d))) continue; // an emulator thread at full load (or its emulation thread >= 75%) needs that clock (its fps won't show it)
            if (d.util >= 0.85) { if ((d.lvl() > d.floorLvl || ms > d.floorRetry) && (busy == null || d.lvl() > busy.lvl())) busy = d; continue; }
            if (d.lvl() > d.floorLvl) { if (pick == null || d.util < pick.util) pick = d; }
            else if ((ms > d.floorRetry || d.util < d.floorUtil * 0.6 && ms - d.probeAt > 60000 || d.util < 0.4 && d.failLvl != d.lvl() && ms - d.probeAt > 30000 && ms - d.bigFailAt > 120000) && (probe == null || d.util < probe.util)) probe = d; // lighter-scene probes at most 1/min // 10 min on it, or a much lighter scene than where it was found
        }
        if (searching && !unknown) { searching = false; saveCaps(); log(sPkg + " lowest clocks found " + capStr()); osd("Lowest clocks for " + appName(sPkg) + ": " + capOsd() + " at " + fps + " fps"); }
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
            if (pick != probe && ms >= soloUntil && ms >= lightBlock && pick.util < 0.4 && ms - pick.bigFailAt > 120000 && jumpOk(pick)) to = Math.min(e - 1, needIdx(pick, 0.7)); // light load: straight to 70% load (85% in one jump lagged)
            if (pick != probe && pick.floorLvl != Integer.MIN_VALUE) to = Math.max(to, pick.floorLvl);
            if (pick == probe) to = pick.util < 0.4 && pick.failLvl != pick.lvl() && ms >= soloUntil ? Math.min(e - 1, needIdx(pick, 0.7)) : e - 1; // light and no real lag set this floor (old hitch raises, saved caps): straight to 70% load, every 30 s
            if (fgS) to = Math.min(e - 1, Math.max(e - 3, needIdx(pick, 0.75))); // FG / emulators: up to 3 steps, never past 75% load (fps can't show their headroom, load can)
            if (to >= e) return; // its floor is at the heat ceiling already
            pick.cap = to; lastBig = e - to > 2; if (lastBig) jumped.add(pick);
        }
        // every other domain whose load says it has headroom (not busy, above its floor) goes down with it, up to 2 steps
        lowAlso.clear();
        if (pick != probe && pick != busy && ms >= soloUntil) for (Dom d : doms) {
            if (d == pick || d.util >= 0.85 || d.lvl() <= d.floorLvl || d.effCap() == 0 || fgS && (d.util >= 0.6 || emuS() && emuHot(d))) continue; // FG / emulators: only clusters with clear headroom come along
            int e = d.effCap(), to = Math.min(e - 1, d.util < 0.4 && ms >= lightBlock && jumpOk(d) ? needIdx(d, 0.7) : Math.max(e - 2, needIdx(d)));
            if (d.floorLvl != Integer.MIN_VALUE) to = Math.max(to, d.floorLvl);
            if (needIdx(d) >= e || to >= e) continue;
            d.undoCap = d.cap; d.undoPark = d.park; if (e - to > 2) jumped.add(d); d.cap = to; lowAlso.add(d);
        }
        if (lastBig) log(sKey + " light load (" + pick.name + " " + Math.round(pick.util * 100) + "%): straight down " + capStr());
        lastLowered = pick; lastLoweredAt = lastLowerAt = ms; good = 0; settle = 4; markDirty();
    }
    static long lastRaisedAt, holdUntil, raiseHold, soloUntil; static int prevJank, lastLowFrom, fpsAtRaise; static double lastLowUtil;
    static boolean jankRaise; // the last raise answered hitches, not low fps
    static final List<Dom> raised = new ArrayList<>(), lowAlso = new ArrayList<>(); // domains raised together / lowered with lastLowered
    // (user 2026-12-12): a domain that has run far under its cap for a minute with fps held doesn't need stepping down 1 at a time:
    // cap it 1 step over the highest clock it really used (any cluster the emulation thread visits shows up in that peak)
    static boolean snapDown(long ms) {
        if (ms < holdUntil || ms - lastRaisedAt < 60000 || good < 40 || ms - lastLowerAt < 2000) return false;
        Dom best = null; int bestTo = 0;
        for (Dom d : doms) {
            if (d.pinned() || d.obsPrev <= 0 || d.obsPrev > d.f[d.top] * 2) continue; // one full window first
            int to = Math.min(d.top, d.idxAtLeast((long) d.ran()) + 1), e = d.effCap();
            if (d.floorLvl != Integer.MIN_VALUE) to = Math.max(to, d.floorLvl);
            if (e - to >= 2 && (best == null || e - to > best.effCap() - bestTo)) { best = d; bestTo = to; }
        }
        if (best == null) return false;
        long was = best.mhz(), ran = Math.round(best.ran() / (best.gpu ? 1e6 : 1e3)); lastParked = false; lastLowFrom = best.effCap(); lastLowUtil = best.util; lastBig = true; jumped.clear(); jumped.add(best); lowAlso.clear();
        best.cap = bestTo; best.obsPrev = 0; best.obsAt = 0;
        lastLowered = best; lastLoweredAt = lastLowerAt = ms; good = 0; settle = 4; markDirty();
        log(sKey + " " + best.name + " ran at most " + ran + " MHz for a minute with fps held: cap " + was + " -> " + best.mhz() + " " + capStr());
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
        rbAt = 0; rbPrime = null; rbMid = null; rbTry = 0; rbKeep = 0; holdUntil = 0;
        { String k0 = sKey; sKey = "x.jtest"; jumped.clear(); jumped.add(gpuDom); jumpResult(false); jumped.add(gpuDom); jumpResult(false); // 2 lags: no more jumps
          if (jumpOk(gpuDom)) throw new AssertionError("jump: still allowed after 2 lags " + learn.getProperty("x.jtest.jump.gpu"));
          jumped.add(gpuDom); jumpResult(true); jumped.add(gpuDom); jumpResult(true); if (!jumpOk(gpuDom)) throw new AssertionError("jump: holds don't re-allow");
          learn.remove("x.jtest.jump.gpu"); sKey = k0; }
        { // launch boost: CPU caps to the top while loading, back to the session's caps when loaded, never learned
          int bc0 = pr.cap; pr.cap = 2; boostUntil = 1; boostAt = 0; boostFor = sPkg; boostCaps();
          if (pr.cap != Math.min(pr.top, pr.ceil()) || lbCaps == null) throw new AssertionError("boost: prime " + pr.cap);
          boostEnd("test"); if (pr.cap != 2 || lbCaps != null || boosting()) throw new AssertionError("boost end: prime " + pr.cap);
          pr.cap = bc0; boostFor = null; lastTopApp = null; }
        cfg.put("core_park", "0"); pr.park = 0; raised.clear();
        // light load: a 20% loaded GPU drops more than 2 steps in one go; a lag right after undoes it without a floor
        for (Dom d : doms) { d.cap = d.floorLvl = 2; d.util = 0.5; }
        g.cap = g.top; g.floorLvl = Integer.MIN_VALUE; g.util = 0.2; soloUntil = holdUntil = 0; lastLowered = null; settle = good = defTicks = 0;
        simTicks(8, 120); if (g.cap > g.top - 3) throw new AssertionError("light jump: " + g.cap);
        simTicks(10, 90); if (g.cap != g.top || g.floorLvl != Integer.MIN_VALUE || g.failLvl != Integer.MIN_VALUE && g.failLvl == g.top) throw new AssertionError("light jump undone: " + g.cap + " floor " + g.floorLvl);
        // clocks all at top, still lagging: memory floor up one step; no fps gain in 3 s: back to scaling and blocked
        for (Dom d : doms) { d.cap = d.floorLvl = d.top; d.park = 0; d.util = 1.0; d.heavyLvl = Integer.MIN_VALUE; }
        noHelp.clear(); noHelpAt = 0; noGain = 0; raised.clear(); raiseHold = lastRaisedAt = 0; lastLowered = null; ddrLvl = 0; ddrUp = false; ddrBlock = ddrAt = 0; settle = good = defTicks = 0;
        simTicks(2, 90); if (ddrLvl != 1) throw new AssertionError("ddr up: " + ddrLvl);
        simTicks(20, 90); if (ddrLvl != 0 || ddrBlock <= testMs) throw new AssertionError("ddr back: " + ddrLvl);
        ddrBlock = 0;
        sceneTest();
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
    // Light-load jumps (straight to 70% load), remembered per game + domain in gov_learn.prop <key>.jump.<dom> = fails,holds.
    // Eden/Odyssey 2026-12-11: 30 of 50 jumps lagged within 10 s (gpu 6/7, cpu7 9/13, cpu3 13/21) = a stutter + a raise each time,
    // and bigFailAt only remembered it 2 min. Two fails more than holds: that domain steps 1-2 at a time in that game.
    static final Set<Dom> jumped = new HashSet<>();
    static int[] jumpRec(Dom d) { String[] v = learn.getProperty(sKey + ".jump." + d.name, "0,0").split(","); try { return new int[]{Integer.parseInt(v[0]), Integer.parseInt(v[1])}; } catch (Exception e) { return new int[]{0, 0}; } }
    static boolean jumpOk(Dom d) { if (sKey == null) return true; int[] r = jumpRec(d); return r[0] < 2 || r[1] >= r[0]; }
    static void jumpResult(boolean ok) {
        if (sKey == null || jumped.isEmpty()) { jumped.clear(); return; }
        for (Dom d : jumped) { int[] r = jumpRec(d); if (ok) r[1] = Math.min(20, r[1] + 1); else r[0] = Math.min(20, r[0] + 1);
            learn.setProperty(sKey + ".jump." + d.name, r[0] + "," + r[1]); if (!ok && !jumpOk(d)) log(sKey + " " + d.name + ": light-load jumps keep lagging here, steps down 1-2 at a time now"); }
        jumped.clear(); save(learn, D + "/gov_learn.prop");
    }
    // lowest step where this domain's current work (util x clock) would sit at its learned okU
    static final Set<Dom> noHelp = new HashSet<>(); static long noHelpAt; // domains whose raise didn't lift fps just now
    // A busy prime in its top steps with the mid cluster parked/slow: the prime does all the work, so mid looks idle and gets parked,
    // so the prime must stay at the top = the costliest MHz on the chip. RotMG, same 60 fps: prime 3187 + mid parked ~8.2 W;
    // prime 2092-2227 + mid 1536-1785 ~7.0 W. With fps held: prime -3 steps, mid up to ~1.8 GHz; lag within 10 s undoes it (10 min block)
    static long rbAt, rbBlock, rbTry, rbKeep; static int rbFails; static Dom rbPrime, rbMid; static int rbPrimeCap, rbMidCap, rbMidPark;
    static boolean rebalance(long ms) {
        if (rbAt > 0 && rbPrime != null && ms - rbAt > 10000) { // held 10 s: demanding areas start from this split too (heavy clocks had the prime at its top)
            rbPrime.heavyLvl = Math.min(rbPrime.heavyLvl, rbPrime.lvl()); rbMid.heavyLvl = Math.max(rbMid.heavyLvl, rbMid.lvl()); rbAt = 0; rbFails = 0; saveCaps(); log(sKey + " rebalance held: heavy clocks now " + rbPrime.name + " " + rbPrime.f[Math.max(0, rbPrime.heavyLvl)] / 1000 + ", " + rbMid.name + " " + rbMid.f[Math.max(0, rbMid.heavyLvl)] / 1000); }
        if (doms.size() < 3 || ms < rbBlock || ms - rbTry < 180000 || ms < holdUntil || good < 12) return false;
        if (lastLowered != null || ms - lastLoweredAt < 10000) return false; // a step down still on trial: its lag would be blamed on the rebalance (RotMG: mid 2457 -> 1056 then rebalance 4 s later, 'rebalance lagged')
        Dom pr = null, mid = null; for (Dom d : doms) if (!d.gpu && (pr == null || d.cpus[0] > pr.cpus[0])) pr = d;
        for (Dom d : doms) if (!d.gpu && d != pr && (mid == null || d.cpus[0] > mid.cpus[0])) mid = d;
        if (pr == null || mid == null || pr.util < 0.85 || pr.park > 0 || pr.effCap() < pr.top - 1) return false;
        int mt = 0; while (mt < mid.top && mid.f[mt] < 1785600) mt++;
        if (mid.parkEff() == 0 && mid.effCap() >= mt) return false; // mid already helps
        rbTry = rbAt = ms; rbPrime = pr; rbMid = mid; rbPrimeCap = pr.cap; rbMidCap = mid.cap; rbMidPark = mid.park;
        pr.cap = Math.max(0, pr.effCap() - 3); mid.park = 0; mid.cap = Math.max(mid.effCap(), mt); mid.floorLvl = Math.max(mid.floorLvl, mt); mid.floorRetry = ms + 600000; lastLowered = null; rbKeep = ms + 600000; holdUntil = ms + 12000; good = 0; settle = 4; markDirty(); // no lowering in the 10 s trial; mid not probed below it for 10 min (a light-load probe dropped it to 729 the same tick = the lag that undid it); mid held there 10 min: parking it again would push the work back onto the prime
        log(sKey + " rebalance: prime's top steps cost the most, mid helps instead " + capStr()); return true;
    }
    static int needIdx(Dom d) { return needIdx(d, 1); }
    static int needIdx(Dom d, double cap) { double w = d.util * d.f[d.effCap()], u = Math.min(d.okU, cap); for (int i = 0; i <= d.top; i++) if (w / d.f[i] <= u) return i; return d.top; }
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
    static boolean canRaise(Dom d) { return d.park > 0 || d.cap < Math.min(d.top, d.ceil()); }
    // nothing helped 3 times: only a clean tier (60/40/30/20/15) is a real limit, e.g. a 30 fps menu; the clocks stay
    static void appLimited() {
        if (ddrUp || ++noGain < 3) return; // a memory floor on trial: judged first
        if (sKey != null && sKey.contains("#fg")) { noGain = 0; return; } // frame generation: output = game fps x n, not a clean tier; a lower target let clocks sink (Roblox 2x held at 96)
        noGain = 0;
        int t = snap(avgFps(8), curHz);
        if (t > 0 && t < target) { target = t; log(sPkg + " target " + t + " (app-limited)"); osd(appName(sPkg) + " runs at " + t + " fps here, holding that"); }
    }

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
    static String domMode(Dom d) { return sPkg == null ? "auto" : d.gpu ? gpuMode(sPkg) : cpuMode(sPkg); }
    static boolean noPark() { String p = sPkg; return p != null && "0".equals(user.getProperty(p + ".park")); }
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
            log(appName(pkg) + " sound stuck after the freeze (track out of the mixer): restarting audioserver"); sh("killall audioserver");
        } catch (Throwable t) { log("sound check: " + t); } }, "audCheck").start(); }
    static long emuUnder(String dump, java.util.Set<String> pids, int[] sr) { long u = -1; // sum of the pids' tracks' Underruns column (-1: none active)
        for (String l : dump.split("\n")) { String[] t = l.trim().split("\\s+"); if (t.length < 23) continue;
            for (int i = 1; i <= 2; i++) if (t[i].equals("yes") || t[i].equals("no")) { if (pids.contains(t[i + 1])) { if (t[i].equals("yes")) u = Math.max(u, 0) + num(t[i + 20], 0); else if (u < 0) u = -2; sr[0] = Math.max(sr[0], (int) num(t[i + 8], 0)); } break; } }
        return u < 0 ? -1 : u; }
    static void emuAudioLoop() {
        long last = -1, quiet = 0, logAt = 0, logT = 0, pidAt = 0, thrAt = 0; int bad = 0; String lp = null; java.util.Set<String> pids = new HashSet<>();
        while (true) try {
            Thread.sleep(1000); long ms = System.currentTimeMillis(); String p = sPkg;
            if (p == null || !EMU.matcher(p).find() || paused || wantPause || standby || !scrOn || !sbPids.isEmpty()) { last = -1; bad = 0; quiet = ms + 3000; emuThrPct = 0; emuJif.clear(); thrAt = 0; continue; } // track restarts after a pause or wake underrun once
            if (!p.equals(lp) || ms - pidAt > 10000) { if (!p.equals(lp)) { lp = p; last = -1; quiet = ms + 5000; } pids = new HashSet<>(Arrays.asList(pidsOf(p).split(" "))); pidAt = ms; }
            { String mp = pidsOf(p).split(" ")[0]; if (!mp.isEmpty()) { int[] th = emuThread(mp, thrAt > 0 ? ms - thrAt : 0); thrAt = ms; emuThrPct = th[0]; emuThrCpu = th[1];
                if (th[0] >= 90 && ms >= quiet) { emuLagAt = ms; if (ms - logT > 60000) { logT = ms; log(sKey + " emulation thread " + th[0] + "% busy on cpu" + th[1] + ": at its limit, raising clocks"); } } } }
            int[] sr = {0}; long u = emuUnder(sh("dumpsys media.audio_flinger"), pids, sr);
            if (u < 0) { last = -1; bad = 0; continue; }
            long d = last >= 0 ? u - last : 0; last = u;
            if (ms < quiet || d <= Math.max(240, sr[0] / 100)) { bad = Math.max(0, bad - 1); continue; } // 10 ms of silence a second (melonDS averaged ~20 ms/s while slowing down; 20 ms never fired)
            if (++bad >= 2) { emuLagAt = ms; if (ms - logAt > 60000) { logAt = ms; log(sKey + " emulator sound running dry (" + d + " frames/s): emulation is behind, raising clocks"); } }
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
            case "temp": { int lim = ci("temp_limit", 85); double f = (Math.max(cpuT, gpuT) - 40.0) / Math.max(5, lim - 40); int c = hsv(120 * (1 - Math.max(0, Math.min(1, f)))); return new int[]{c, c}; }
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
            else if (show && on("led_heat") && Math.max(cpuT, gpuT) >= ci("temp_limit", 85) - 2) { warn = 0xFF7A00; wp = 0.7; }
            else if (show && on("led_charge") && battChg && sPkg == null) { warn = 0x20FF50; wp = 3.2; }
            boolean act = show && (warn >= 0 || !"system".equals(m));
            if (!act) { if (ambOn) { ambOn = false; if (show || !standby && !ledsOff) { if (ledDark) { ledDark = false; ledsEnable(true); } restoreLedColour(); } } Thread.sleep(1000); continue; }
            if (warn < 0 && "off".equals(m)) { if (!ledDark) { for (int k = 0; k < 2; k++) write0(LEDF[k] + "enable", "0"); ledDark = true; } ambOn = true; Thread.sleep(1000); continue; }
            if (ledDark) { for (int k = 0; k < 2; k++) write0(LEDF[k] + "enable", "1"); ledDark = false; for (int k = 0; k < 2; k++) { ambW[k] = new int[]{-1, -1, -1}; led2W[k][0] = -1; } }
            boolean amb = warn < 0 && "ambient".equals(m), anim = warn >= 0 || m.equals("breath") || m.equals("rainbow") || m.equals("cycle");
            Thread.sleep(anim ? 66 : 200); ms = System.currentTimeMillis(); // animations at 15 Hz, the rest at 5 Hz (eased)
            if (ms - briAt > 2000) { briAt = ms; try { bri = Double.parseDouble(getSys(LED)); } catch (Exception e) { } }
            double eb = bri; { String sp = sPkg; long lb = sp != null ? num(user.getProperty(sp + ".ledbri"), -1) : -1; if (lb >= 0) eb = lb / 100.0 * heatDim; } // per-game brightness (the app's setting already carries the heat dim)
            if (amb) eb *= autoK(Math.max(cpuT, gpuT), Math.max(60, Math.min(85, ci("temp_limit", 85)))); // Auto: dimmer as the Thor heats up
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
    static Object capArgsOf(int w, int h) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        if (capTok == null) capTok = sc.getMethod("getInternalDisplayToken").invoke(null); // the top (internal) display
        Class<?> b = Class.forName("android.view.SurfaceControl$DisplayCaptureArgs$Builder");
        Object bl = b.getConstructor(Class.forName("android.os.IBinder")).newInstance(capTok);
        b.getMethod("setSize", int.class, int.class).invoke(bl, w, h);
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
        if (capArgs == null) capArgs = capArgsOf(CW, CH);
        int[] px = shot(capArgs, CW, CH); if (px == null) return null;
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
    static synchronized void dimPanel(int i, String path) { // tick (heat) and the HDR thread (12 Hz)
        String key = i == 0 ? "bl0" : "blh1";
        long cur = num(read(path), -1); if (cur <= 0) return;
        // bottom at Thor Manager's own dim level (or below): that's its brightness, leave it (it restores bl1 itself)
        if (i == 1 && (cur <= BL_LOW || dash != null && dash.dim)) return; // our last write is kept: Thor Manager puts that value back, so it still reads as ours
        long bw = i == 1 ? botRaw() : -1; boolean unforce = i == 1 && bw < 0 && botPre > 0; // bottom slider set (or joined) / just cleared
        if (bw > 0) { if (botPre < 0) botPre = blW[1] < 0 ? cur : blB[1]; blB[1] = bw; } // the bottom slider is the base; the brightness from before is kept for later
        else if (unforce) { blB[1] = botPre; botPre = -1; }
        else if (blW[i] < 0 || cur != blW[i]) blB[i] = cur; // not our value: the brightness you (or auto brightness) set
        double gain = heatDim * autoDim() * (i == 0 ? hdrRho : 1); // top panel: HDR headroom on top of your brightness (HDR ramps out when hot)
        if (Math.abs(gain - 1) > 0.002 || bw > 0) {
            if (blW[i] < 0 && bw < 0) { state.setProperty(key, String.valueOf(blB[i])); save(state, D + "/gov.state"); }
            long want = Math.min(4095, Math.max(i == 1 ? BL_LOW + 1 : 1, Math.round(blB[i] * gain)));
            if (cur != want) write(path, want);
            blW[i] = want; if (i == 0) hdrEff = hdrRho > 1 ? Math.max(1, want / (blB[i] * heatDim * autoDim())) : 1;
        } else if (blW[i] >= 0 || unforce) { // cooled / boost off / bottom slider cleared: back to the brightness it had
            write(path, blB[i]); blW[i] = -1; state.remove(key); save(state, D + "/gov.state"); if (i == 0) hdrEff = 1;
        } else if (i == 0) hdrEff = 1;
    }


    // ================= Banners (user 2026-12-12): small notifications that drop in from the top of the top screen and leave by
    // themselves. Not touchable, never focused, hardware drawn (composited by the display: no fps cost), one at a time, queued.
    // banner(title, text, kind): kind 0 = info (accent), 1 = tip (gold), 2 = warning (red; waits out standby, tips are dropped there).
    static final ArrayDeque<String[]> banQ = new ArrayDeque<>(); static boolean banBusy; static final HashMap<String, Long> banSeen = new HashMap<>();
    static void banner(String title, String text, int kind) {
        if (ui == null || ctx == null || testing) return;
        long n = System.currentTimeMillis(); String k = title + "|" + text;
        synchronized (banQ) { Long t = banSeen.get(k); if (t != null && n - t < 30000) return; banSeen.put(k, n); if (banSeen.size() > 64) banSeen.clear(); if (banQ.size() >= 4) banQ.pollFirst(); banQ.add(new String[]{title, text == null ? "" : text, String.valueOf(kind)}); }
        log("banner: " + title + (text == null || text.isEmpty() ? "" : " | " + text)); ui.post(ThorGov::banNext);
    }
    static void banNext() { // UI thread
        if (banBusy) return; String[] b; synchronized (banQ) { b = banQ.poll(); } if (b == null) return;
        if (!sbWins.isEmpty() || standby || !scrOn) { if ("2".equals(b[2])) { synchronized (banQ) { banQ.addFirst(b); } ui.postDelayed(ThorGov::banNext, 3000); } else ui.post(ThorGov::banNext); return; }
        try {
            fonts(); Object[] dw = displayWin(0); final WindowManager wm = (WindowManager) dw[1]; int W = (Integer) dw[2];
            final Banner v = new Banner((android.content.Context) dw[0], b[0], b[1], (int) num(b[2], 0), W - 120);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(v.w, Banner.H, 2015, 8 | 16 | 256 | 512, -3); // not focusable, not touchable: games never notice it
            lp.gravity = 48 | 1; lp.privateFlags |= 0x20000000; lp.setTitle("ThorTunerBanner"); hwAccel(lp);
            wm.addView(v, lp); banBusy = true;
            v.play("2".equals(b[2]) ? 5200 : b[1].length() > 50 ? 4800 : 3600, () -> { try { wm.removeView(v); } catch (Throwable t) { } banBusy = false; ui.postDelayed(ThorGov::banNext, 350); });
        } catch (Throwable t) { banBusy = false; log("banner: " + t); }
    }
    static class Banner extends View {
        static final int H = 120, PH = 88, TOP = 18; // window, pill height, gap from the screen edge
        final String title, text; final int kind, w; float k; // k = how far in (0..1)
        final android.graphics.Paint p = new android.graphics.Paint(1); final android.graphics.Typeface tb = font("InterVariable.ttf", 650), tr = font("InterVariable.ttf", 450);
        String t1, t2;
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
            float y = TOP - (1 - k) * (PH + TOP + 8), r = PH / 2f; int acc = kind == 2 ? 0xFFFF453A : kind == 1 ? 0xFFF5C542 : Dash.ACC == 0xFFFFFFFF ? 0xFF34D399 : Dash.ACC;
            c.save(); c.translate(0, y); p.setAlpha(255);
            p.setStyle(android.graphics.Paint.Style.FILL); p.setColor(kind == 2 ? 0xF22A0D0D : 0xF0141414); c.drawRoundRect(2, 0, w - 2, PH, r, r, p);
            p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(2); p.setColor(kind == 2 ? 0xAAFF453A : 0x40FFFFFF); c.drawRoundRect(2, 1, w - 2, PH - 1, r, r, p);
            p.setStyle(android.graphics.Paint.Style.FILL); p.setColor(acc); c.drawCircle(48, PH / 2f, 22, p);
            p.setColor(kind == 0 ? 0xFF000000 : kind == 1 ? 0xFF000000 : 0xFFFFFFFF); p.setTypeface(tb); p.setTextSize(28); String g = kind == 2 ? "!" : kind == 1 ? "i" : "✓"; c.drawText(g, 48 - p.measureText(g) / 2, PH / 2f + 10, p);
            boolean two = !t2.isEmpty(); p.setColor(0xFFFFFFFF); p.setTypeface(tb); p.setTextSize(27); c.drawText(t1, 96, two ? 38 : PH / 2f + 10, p);
            if (two) { p.setColor(kind == 2 ? 0xFFFFB4AE : 0xFFB0B0B0); p.setTypeface(tr); p.setTextSize(23); c.drawText(t2, 96, 70, p); }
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
        "Standby kicks in after 15 s idle: lowest clocks, muted, any button wakes it"};
    static int tipLast = -1; static String banTop; static String appliedPkg; static long appliedAt;
    static String tip() { int i; do { i = (int) (Math.random() * TIPS.length); } while (i == tipLast && TIPS.length > 1); tipLast = i; return TIPS[i]; }
    static void loadBanner(String pkg) { int hz = hzOf(keyOf(pkg), pkg); String m = hzSrc(keyOf(pkg), pkg); banner("Loading " + appName(pkg), (("set".equals(m) || "cap".equals(m) || "forced".equals(m)) ? hz + " Hz · " : "") + "Tip: " + tip(), 1); }
    // what was put in place for this game, one line
    static String applied(String pkg) {
        List<String> a = new ArrayList<>();
        a.add(curHz + " Hz" + ("auto".equals(hzMode) ? " (Auto)" : ""));
        String fg = gget(pkg, "fg", "off"), cd = "/data/data/" + pkg + "/cache/"; if (!"off".equals(fg) && fgWhy(pkg) == null && !new File(cd + "angle_failed").exists() && !new File(cd + "zerofg_failed").exists()) a.add(fg + "x frame gen"); // crashed before = skipped
        a.add(sysFor(pkg) ? "AYN clocks" : "max".equals(cpuMode(pkg)) ? "CPU Max" : "cool".equals(cpuMode(pkg)) ? "CPU Cool" : "Auto clocks");
        String f = user.getProperty(pkg + ".flt"); int fi = f == null ? -1 : Arrays.asList(FN).indexOf(f); if (fi > 0) a.add(FL[fi] + " filter");
        String h = user.getProperty(pkg + ".hdr"); int hi = h == null ? -1 : Arrays.asList(HDRN).indexOf(h); if (hi > 0) a.add("HDR " + HDRL[hi]);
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
        String key = "replay".equals(k) || pkg == null ? k : pkg + "." + k; // no game: the setting for outside games (Join / Auto brightness)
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
            case "hdr": if (live) hdrOn = v == null ? "off" : v; break; // tt_gset tests; Thor Manager taps use reqHdr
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
    static double powerNow() { String st = read(BAT + "status"); if (st == null || !st.trim().startsWith("Discharging")) return -1; return Math.abs(num(read(BAT + "current_now"), 0)) * (double) num(read(BAT + "voltage_now"), 0) / 1e12; }
    static double tdpOf(String pkg) { try { return Math.max(0, Math.min(20, Double.parseDouble(gget(pkg, "tdp", "0")))); } catch (Exception e) { return 0; } }
    static double tdpWeight(Dom d) { return d.gpu ? 1.3 : d.name.equals("cpu7") ? 1.2 : d.name.equals("cpu3") ? 1.0 : 0.5; }
    static void tdpStep(long ms, double p) {
        double w = sPkg == null || sysClocks() || paused ? 0 : tdpOf(sPkg);
        if (p > 0) pwrEma = pwrEma < 0 ? p : pwrEma + (p - pwrEma) * 0.25;
        if (w <= 0) { if (tdpOnNow) { for (Dom d : doms) d.pceil = 999; tdpOnNow = false; markDirty(); } return; }
        if (!tdpOnNow) { for (Dom d : doms) d.pceil = d.top; tdpOnNow = true; }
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
            if (!up || pauseView == null) { log("pause: the pause screen didn't open in " + (up ? "time" : "6 s") + ", not paused"); ui.post(() -> pauseWindow(false)); note("Couldn't pause " + appName(pkg)); return; }
            long w0 = System.currentTimeMillis(); while (inputPending(pkg) && System.currentTimeMillis() - w0 < 4000) try { Thread.sleep(50); } catch (InterruptedException e) { } // frozen with a focus event unanswered = Android's "isn't responding" 5 s later
            long wq = System.currentTimeMillis() - w0; if (wq > 100) log("pause: waited " + wq + " ms for " + appName(pkg) + " to take its focus change");
            pausedPids = pidsOf(pkg); if (!pausedPids.isEmpty()) { state.setProperty("paused", pausedPids); save(state, D + "/gov.state"); audBefore = audTracks(sh("dumpsys media.audio_flinger"), pausedPids, true).keySet(); signal(pausedPids, 19); }
            paused = true; log(pkg + " paused (" + pausedPids + ")"); if (!autoPause) note(appName(pkg) + " paused");
        } else {
            govQuietUntil = System.currentTimeMillis() + 3000; if (!pausedPids.isEmpty()) { signal(pausedPids, 18); audCheck(sPkg, pausedPids); } pausedPids = ""; state.remove("paused"); save(state, D + "/gov.state");
            paused = false; autoPause = false; synchronized (pauseLock) { if (!wantPause) pauseLock.notifyAll(); }
            ui.post(() -> pauseWindow(false)); log("resumed " + sPkg); if (sPkg != null) note(appName(sPkg) + " resumed");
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
        final android.graphics.RectF rf = new android.graphics.RectF(); float k, o; boolean startDown;
        PauseView(android.content.Context c, boolean light, String game) { super(c); this.light = light; this.game = game; }
        static long real(long ms) { float ds = android.animation.ValueAnimator.getDurationScale(); return (long) (ms / (ds > 0.05f ? ds : 1)); }
        void in() { android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0, 1); va.setDuration(real(650)); va.setInterpolator(new android.view.animation.LinearInterpolator());
            va.addUpdateListener(an -> { k = (Float) an.getAnimatedValue(); invalidate(); }); va.start(); }
        public void out() { android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0, 1); va.setDuration(real(260)); va.setInterpolator(new android.view.animation.LinearInterpolator());
            va.addUpdateListener(an -> { o = (Float) an.getAnimatedValue(); invalidate(); }); va.start(); }
        @Override protected void onDraw(android.graphics.Canvas c) {
            float W = getWidth(), Hh = getHeight(), cx = W / 2, cy = Hh * 0.42f, s = Hh / 1080f, fo = 1 - o * o, sc0 = 1 + 0.25f * o;
            float sk = Face.seg(k, 0, 0.45f) * fo;
            pt.setShader(new android.graphics.LinearGradient(0, 0, 0, Hh, light ? new int[]{0x40000000, 0x99000000} : new int[]{0xA0000000, 0xE6000000}, null, android.graphics.Shader.TileMode.CLAMP));
            pt.setAlpha((int) (255 * sk)); c.drawRect(0, 0, W, Hh, pt); pt.setShader(null); pt.setAlpha(255);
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
        @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) { if (e.getKeyCode() == 108) { if (e.getAction() == 0) startDown = true; else if (startDown) { startDown = false; requestPause(false, "Start button"); } } return true; } // a Start already held when the pause came doesn't count; no key reaches the frozen game
        @Override public boolean onTouchEvent(android.view.MotionEvent e) { return true; } // absorbed
    }
    // ---- Screenshot (top screen) to Pictures/Screenshots, and instant replay: 20 s screen recordings in a ring of two (720p, hardware
    // encoder, no audio), only while turned on, in a game, screen awake. Save = the finished previous part + the current part, cut now.
    static String topSf;
    static String topSf() { if (topSf == null) { Matcher m = Pattern.compile("Display (\\d+) \\(HWC display 0\\)").matcher(sh("dumpsys SurfaceFlinger --display-id")); topSf = m.find() ? m.group(1) : ""; } return topSf; }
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
    static void scan(String f) { sh("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://" + f + " >/dev/null 2>&1"); }
    static volatile boolean shotBusy;
    // in-process capture (SurfaceControl, ~30 ms) shown at once; the PNG is written after (screencap through a shell + decoding the file again
    // took 3-7 s). The pause screen is hidden for the capture: shots from Game settings (game auto-paused) came out as the pause screen
    static void screenshot() {
        if (shotBusy) return; shotBusy = true; long t0 = System.currentTimeMillis();
        try {
            String f = "/sdcard/Pictures/Screenshots/ThorTuner_" + stamp(sPkg != null ? sPkg : vis[0]) + ".png";
            android.graphics.Bitmap bm = null; final View pv = pauseView;
            try {
                if (pv != null) { java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1); ui.post(() -> { pv.setVisibility(4); l.countDown(); }); l.await(500, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(50); }
                long c0 = System.currentTimeMillis(); bm = captureBitmap(); log("screenshot: captured in " + (System.currentTimeMillis() - c0) + " ms");
            } catch (Throwable t) { log("screenshot capture: " + t); }
            finally { if (pv != null) ui.post(() -> { if (pauseView == pv) pv.setVisibility(0); }); }
            if (bm == null) { // fallback: the old shell path
                String id = topSf(); sh("mkdir -p /sdcard/Pictures/Screenshots; screencap " + (id.isEmpty() ? "" : "-d " + id + " ") + "-p " + f);
                if (new File(f).length() > 0) { android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options(); o.inSampleSize = 3; shotAnim(android.graphics.BitmapFactory.decodeFile(f, o)); shotDone(f, t0); } else note("Screenshot failed");
                return; }
            shotAnim(android.graphics.Bitmap.createScaledBitmap(bm, bm.getWidth() / 3, bm.getHeight() / 3, true));
            new File("/sdcard/Pictures/Screenshots").mkdirs();
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) { bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o); } catch (Throwable t) { log("screenshot save: " + t); new File(f).delete(); }
            bm.recycle();
            if (new File(f).length() > 0) shotDone(f, t0); else note("Screenshot failed");
        } finally { shotBusy = false; }
    }
    static void shotDone(String f, long t0) { scan(f); lastSaved = "Screenshot " + new File(f).getName(); note("Screenshot saved to Pictures/Screenshots"); log("screenshot " + f + " (" + (System.currentTimeMillis() - t0) + " ms)"); }
    static android.graphics.Bitmap captureBitmap() throws Exception { // top screen at full size, software ARGB copy
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        if (capTok == null) capTok = sc.getMethod("getInternalDisplayToken").invoke(null);
        Class<?> b = Class.forName("android.view.SurfaceControl$DisplayCaptureArgs$Builder");
        Object args = b.getMethod("build").invoke(b.getConstructor(Class.forName("android.os.IBinder")).newInstance(capTok));
        Object shot = sc.getMethod("captureDisplay", args.getClass()).invoke(null, args); if (shot == null) return null;
        android.graphics.Bitmap hw = (android.graphics.Bitmap) shot.getClass().getMethod("asBitmap").invoke(shot), bm = hw == null ? null : hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
        try { Object hb = shot.getClass().getMethod("getHardwareBuffer").invoke(shot); hb.getClass().getMethod("close").invoke(hb); } catch (Throwable t) { }
        if (hw != null) hw.recycle(); return bm;
    }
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
    static volatile List<String> galFiles = new ArrayList<>(); static volatile String galFor, galView, galBigFor; static volatile long galAt; static volatile android.graphics.Bitmap galBig;
    static final Map<String, android.graphics.Bitmap> galThumbs = new java.util.concurrent.ConcurrentHashMap<>();
    static void galScan(String pkg) {
        String pre = "ThorTuner_" + appName(pkg).replaceAll("[^A-Za-z0-9]+", "") + "_"; List<File> fs = new ArrayList<>();
        for (String d : new String[]{"/sdcard/Pictures/Screenshots", "/sdcard/Movies"}) { File[] l = new File(d).listFiles(); if (l != null) for (File f : l) { String n = f.getName(); if (n.startsWith(pre) && (n.endsWith(".png") || n.endsWith(".mp4"))) fs.add(f); } }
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
    static void galLoad(String f) { new Thread(() -> { android.graphics.Bitmap b = thumbOf(f, 2), old = galBig; galBig = b; galBigFor = f; if (old != null && old != b) old.recycle(); Dash d = dash; if (d != null) d.kick(); }).start(); }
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

    // ---- Play time and power per game (gov_learn.prop <pkg>.play_s, .mwh, .dis_s)
    static double sessWh, sessDis;
    static void statsEnd() {
        long dur = (System.currentTimeMillis() - sStart) / 1000; if (dur < 30 || sPkg == null) return;
        learn.setProperty(sPkg + ".play_s", String.valueOf(num(learn.getProperty(sPkg + ".play_s"), 0) + dur));
        learn.setProperty(sPkg + ".mwh", String.valueOf(num(learn.getProperty(sPkg + ".mwh"), 0) + Math.round(sessWh * 1000)));
        learn.setProperty(sPkg + ".dis_s", String.valueOf(num(learn.getProperty(sPkg + ".dis_s"), 0) + Math.round(sessDis)));
        save(learn, D + "/gov_learn.prop");
    }
    static String played(String pkg) {
        if (pkg == null) return ""; boolean live = pkg.equals(sPkg);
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
    // ---- launch boost (user 2026-12-11): an app opening runs its CPUs pinned at full clocks while it loads, then normal control.
    // Before a session the caps are already the top; pinning the minimum too skips the ramp. A game's session starts as soon as
    // frames show (often a loading screen): its CPU caps stay at the top and the search waits until fps holds >= 90% of the
    // target for 5 s (loaded), at most 30 s (apps 6 s), and never within 4 C of the heat limit. GPU untouched (loading is CPU work).
    static long boostUntil, boostAt; static String boostFor, lastTopApp; static int[] lbCaps; static int boostOk, boostIdle;
    static boolean boosting() { return boostUntil > 0; }
    static void boostTick(long ms, String top, int limit) {
        if (top != null && !top.equals(lastTopApp) && !isHome(top) && !top.equals("dev.claude.thortuner") && on("launch_boost")) {
            boolean g = isGame(top); boostAt = ms; boostUntil = ms + (g ? 30000 : 6000); boostFor = top; boostOk = boostIdle = 0; markDirty();
            if (g) log("launch boost: " + top + " loading at full CPU clocks");
        }
        lastTopApp = top;
        if (!boosting()) return;
        boolean loaded = sPkg != null && sPkg.equals(boostFor) && ms - boostAt > 4000 && fps >= target * 0.9 && ++boostOk >= 20; // 20 ticks x 250 ms = 5 s
        if (sPkg == null || !sPkg.equals(boostFor)) boostOk = 0;
        double cu = 0; for (Dom d : doms) if (!d.gpu) cu = Math.max(cu, d.util);
        boostIdle = cu < 0.4 ? boostIdle + 1 : 0; boolean idle = ms - boostAt > 3000 && boostIdle >= 12; // 3 s with no CPU busy: nothing is loading (a static menu never shows 'loaded' fps)
        if (ms >= boostUntil || loaded || idle || temp >= limit - 4 || standby || !boostFor.equals(top) && !boostFor.equals(vis[1])) boostEnd(loaded ? "loaded" : idle ? "idle" : ms >= boostUntil ? "time" : temp >= limit - 4 ? "heat" : "left");
    }
    static void boostCaps() { // in a session: CPU caps at the top while loading, saved to go back to
        if (lbCaps == null) { lbCaps = new int[doms.size() * 2]; for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); lbCaps[2 * i] = d.cap; lbCaps[2 * i + 1] = d.park; } }
        boolean ch = false; for (Dom d : doms) if (!d.gpu && (d.cap != Math.min(d.top, d.ceil()) || d.park != 0)) { d.cap = Math.min(d.top, d.ceil()); d.park = 0; ch = true; }
        if (ch) markDirty();
    }
    static void boostEnd(String why) {
        boolean g = boostFor != null && isGame(boostFor); boostUntil = 0; boostOk = 0;
        if (lbCaps != null) { for (int i = 0; i < doms.size(); i++) { Dom d = doms.get(i); if (!d.gpu) { d.cap = lbCaps[2 * i]; d.park = lbCaps[2 * i + 1]; } } lbCaps = null; good = 0; holdUntil = System.currentTimeMillis() + 3000; }
        markDirty(); if (g) log("launch boost off (" + why + ", " + (System.currentTimeMillis() - boostAt) / 1000 + " s)");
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
        ui.post(() -> { int v = up ? 4 : 0; Dash d = dash; if (d != null) d.setVisibility(v); if (blankView != null) blankView.setVisibility(v); });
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
            for (Object d : (Object[]) dm.getClass().getMethod("getDisplays").invoke(dm)) { int id = (Integer) d.getClass().getMethod("getDisplayId").invoke(d); if (id != 0) return id; }
        } catch (Throwable t) { }
        return -1;
    }
    static void showBlankAsync(boolean refocus) {
        new Thread(() -> {
            int d = bottomDisplay();
            if (d > 0) {
                sh("am start --display " + d + " --activity-no-animation -n " + BLANK_PKG + "/.BlankActivity");
                for (int i = 0; i < 15; i++) {
                    try { Thread.sleep(200); } catch (InterruptedException e) { return; }
                    if (BLANK_PKG.equals(visibleTop()[1])) {
                        blankShownAt = System.currentTimeMillis(); blankIsActivity = true;
                        // starting it made the bottom display the focused one (its window can't take focus): gamepad keys would go nowhere
                        if (refocus) refocusGame();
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
                if (comp != null && BLANK_PKG.equals(comp.getClass().getMethod("getPackageName").invoke(comp)) && c.getField("displayId").getInt(t) != 0)
                    atm.getClass().getMethod("removeTask", int.class).invoke(atm, c.getField("taskId").getInt(t));
            }
        } catch (Throwable t) { log("blank remove failed " + t); }
    }
    static final Pattern DISP_ID = Pattern.compile("mDisplayId=(\\d+)");
    static boolean usesOtherDisplay(String pkg) { // a Presentation / second window of the app on the bottom screen
        String all = dump(wms, "windows"), key = "package=" + pkg + " ", sep = "\n  Window #";
        for (int i = all.indexOf(key); i >= 0; i = all.indexOf(key, i + 1)) { // only the app's own window blocks (split() ran a regex over every window)
            int a = all.lastIndexOf(sep, i), b = all.indexOf(sep, i); String blk = all.substring(Math.max(0, a), b < 0 ? all.length() : b);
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
        if (dashHidden != null && top != null && !isHome(top) && !top.equals(dashHidden)) dashHidden = null;
        if (dashOn && !autoDash) {
            if (!screen) { dashOn = false; ui.post(ThorGov::removeDash); blankFor = null; blankIsActivity = false; removeBlankTask(); }
            bottomState = "dash"; return;
        }
        if (blankFor != null && !blankFor.equals(top)) { hideBlank("left " + blankFor); }
        // the black screen closed itself: double tap (or HOME sent to the bottom screen) -> bottom stays on for this app
        if (blankFor != null && blankIsActivity && System.currentTimeMillis() - blankShownAt > 2000 && !BLANK_PKG.equals(bot)) {
            recovered.add(blankFor); blankFor = null; blankIsActivity = false; log("bottom on (double tap)");
        }
        if (top != null && !recovered.isEmpty() && !recovered.contains(top)) recovered.clear();
        // learned on the fly (DS/3DS emulators, dual-screen games): every 5 s, does the app on top draw on the bottom screen?
        // yes -> bottom on now and remembered (pkg.bottom=1); a remembered app that draws nothing there for 60 s is forgotten
        if (screen && top != null && !isHome(top)) {
            // a new app gets the full delay before blanking and is checked at once (the learned flag is only a first guess)
            if (!top.equals(botTop)) { botUse = "1".equals(learn.getProperty(top + ".bottom")); botTop = top; botSeenAt = ms; blankSince = 0; botChkAt = 0; }
            if (ms - botChkAt >= (blankFor != null || botUse ? 2000 : 5000)) { // faster while black or in use: a DS game's bottom screen must come back quickly
                botChkAt = ms; String k = top + ".bottom"; boolean known = "1".equals(learn.getProperty(k));
                if (usesOtherDisplay(top)) {
                    botSeenAt = ms; botUse = true;
                    if (!known) { learn.setProperty(k, "1"); save(learn, D + "/gov_learn.prop"); log("learn " + top + " uses the bottom screen"); osd(appName(top) + " uses the bottom screen: kept on"); }
                    if (autoDash) { autoDash = false; dashOn = false; ui.post(ThorGov::removeDash); log("Thor Manager hidden: " + top + " draws on the bottom screen"); } // never over a game's bottom screen
                    if (blankFor != null && !under(top, bot)) hideBlank(top + " draws on the bottom screen");
                } else {
                    if (botUse) log(top + " draws nothing on the bottom screen now");
                    botUse = false; // nothing there now (emulator menu, settings): Thor Manager may show
                    if (known && ms - botSeenAt > 60000) { learn.remove(k); save(learn, D + "/gov_learn.prop"); log("learn " + top + " no longer uses the bottom screen"); }
                }
            }
        }
        boolean want = on("bottom_blank") && screen && top != null && !isHome(top) && gameLike(top) && isHome(bot) && !recovered.contains(top) && !usesBottom(top) && !keepBottom.contains(top);
        boolean pause = screen && under(top, bot); // dual-screen game: black activity UNDER its bottom-screen window pauses Cocoon
        if (pause && blankFor == null && System.currentTimeMillis() - blankFailAt > 60000) { blankFor = top; showBlankAsync(true); log("bottom launcher paused under " + top + "'s bottom screen"); }
        if (!want && !pause) { blankSince = 0; if (blankFor != null && screen) hideBlank("needed"); }
        else if (blankFor == null && !kbUp && System.currentTimeMillis() - blankFailAt > 60000) { // typing on the bottom keyboard: nothing new over it
            if (blankSince == 0) blankSince = ms;
            else if (ms - blankSince >= (known(top) ? 1000L : ci("bottom_delay", 6) * 1000L)) { // a new app: time to show it uses the bottom screen
                { blankFor = top; showBlankAsync(true); log("bottom blanked for " + top); osd(on("bottom_dash") ? "Thor Manager on the bottom screen" : "Bottom screen off, double tap it to wake"); }
            }
        }
        if (screen && !kbUp && blankFor != null && blankFor.equals(top) && !dashOn && on("bottom_dash") && !blankFor.equals(dashHidden) && !usesBottom(top)) {
            dashOn = autoDash = true; ui.post(ThorGov::showDash); log("Thor Manager on the bottom screen for " + top);
        }
        bottomState = dashOn ? "dash" : pause && blankFor != null ? "used" : blankFor != null ? "blank" : recovered.contains(top) ? "recovered" : top != null && (usesBottom(top) || keepBottom.contains(top)) ? "used" : "on";
    }
    // bottom_pause: the game draws its bottom screen in a Presentation window (layer 31000, above activities at 21000), so
    // Cocoon's activity under it stays resumed and keeps rendering (~85% of a core). A black activity between them stops it.
    static boolean under(String top, String bot) { return on("bottom_pause") && top != null && !isHome(top) && (bot == null || isHome(bot) || BLANK_PKG.equals(bot)) && usesBottom(top) && !recovered.contains(top); }
    static String botTop; static long botChkAt, botSeenAt;
    static boolean known(String p) { // learned anything as a game (emulators: under pkg#game), or has a Thor Manager setting
        if (hands.contains(p) || learn.getProperty(p + ".api") != null || learn.getProperty(p + ".hz") != null || user.getProperty(p + ".hz") != null) return true;
        for (String k : learn.stringPropertyNames()) if (k.startsWith(p + "@") || k.startsWith(p + "#")) return true;
        return false;
    }
    // ---------------- button layout per game: Odin's Controller style, written the way its quick tile does
    // (mode 0 "Xbox style" = PS5/Xbox positions: bottom confirms; 1 "Standard" = as printed, Nintendo; 2 = buttons off)
    static final String[] NINTENDO = {"eden", "yuzu", "sudachi", "citron", "skyline", "strato", "melonds", "drastic", "azahar", "citra", "lime3ds",
        "dolphin", "cemu", "mupen64", "m64plus", "recompa", "bananative", "wiids", "mgba", "myboy", "pizzaboy", "snes9x", "nostalgia"};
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
        boolean game = top != null && !isHome(top) && (top.equals(sPkg) || known(top) || nintendo(top));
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
                        if (type == 1 || type == 2 || type == 3 && (touch || axis(ax, code, value))) input();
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
    static void input() { lastInput = System.currentTimeMillis(); if (standby) { standby = false; sbOffAt = lastInput; ui.post(ThorGov::standbyOff); } }
    static long sbTickAt, bootAt; static String sbFor;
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
        if (standby || !on("standby") || ms - lastInput < ci("standby_s", 15) * 1000L) return;
        if (grabsInput(a, ms)) { lastInput = ms; return; } // its pad input is invisible to us: no idle to judge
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
    static void standbyOn(String app, String name) {
        if (!standby || !sbWins.isEmpty()) return;
        ui.postDelayed(() -> { if (standby) sbPower(true); }, 1300); ledsWant(false);
        Object icon = null;
        try {
            fonts();
            if (app != null && !appSet) { // inflating XML (adaptive) icons asks ActivityThread's Application for resources: app_process has none
                Class<?> at = Class.forName("android.app.ActivityThread"), ac = Class.forName("android.app.Application");
                Object th = at.getMethod("currentActivityThread").invoke(null), ap = ac.newInstance();
                Method m = Class.forName("android.content.ContextWrapper").getDeclaredMethod("attachBaseContext", Class.forName("android.content.Context")); m.setAccessible(true); m.invoke(ap, ctx);
                Field f = at.getDeclaredField("mInitialApplication"); f.setAccessible(true); f.set(th, ap); appSet = true;
            }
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
                v.setAlpha(0); wm.addView(v, lp); sbWins.add(new Object[]{wm, v}); ui.post(v); v.intro(); if (fltView != null) fltView.setVisibility(4); if (fltBot != null) fltBot.setVisibility(4); // no scanlines over the standby face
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
                if (standby && p.equals(sbPids) && !paused) signal(p, 19); else { sbPids = ""; if (pausedPids.isEmpty()) { state.remove("paused"); save(state, D + "/gov.state"); } }
                log("standby: thawed " + appName(pkg) + " " + (System.currentTimeMillis() - t0) + " ms to answer Android"); }
        } catch (Throwable t) { log("standby guard: " + t); return; }
    }
    static void sbFreeze(String pkg, boolean on) { synchronized (sbFzLock) {
        if (on) { if (!standby || paused || wantPause || !sbPids.isEmpty() || !pkg.equals(sPkg)) return;
            String p = pidsOf(pkg); if (p.isEmpty() || !standby) return;
            if (pausedPids.isEmpty()) { state.setProperty("paused", p); save(state, D + "/gov.state"); } // a daemon restart thaws it
            audBefore = audTracks(sh("dumpsys media.audio_flinger"), p, true).keySet(); signal(p, 19); sbPids = p; log("standby: " + appName(pkg) + " held");
            new Thread(() -> sbGuard(pkg, p), "sbGuard").start(); }
        else { String p = sbPids; if (p.isEmpty()) return; if (!paused) { govQuietUntil = System.currentTimeMillis() + 3000; signal(p, 18); audCheck(sPkg, p); } sbPids = ""; // paused meanwhile: the pause owns it now
            if (pausedPids.isEmpty()) { state.remove("paused"); save(state, D + "/gov.state"); } log("standby: game let go"); } } }
    // standby: media muted, sensors off, Battery Saver on (not while charging); each undone on wake/screen off only if we did it
    // (gov.state sb = what was done), so a mute or saver the user set stays. Off the UI thread: shell calls take ~100 ms each.
    static volatile boolean sbPowWant; static final Object sbLock = new Object();
    static void sbPower(boolean on0) {
        if (ctx == null) return; // self-test run
        sbPowWant = on0;
        new Thread(() -> { synchronized (sbLock) { boolean on = sbPowWant; try { // own lock: holding the class lock through these shell calls (~1.5 s) blocked every sysfs read (readSys) on the UI thread, so the standby exit animation drew 4 frames // the latest wish wins: threads can run out of order (an unmute that ran before the mute left games silent after unpausing)
            Object am = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "audio");
            // master mute, not stream mute: a muted stream reads volume 0 and Odin GameAssistant saves that 0 as the level (lid close/open)
            Method adj = am.getClass().getMethod("setMasterMute", boolean.class, int.class);
            if (on) {
                if (state.getProperty("sb") != null) return;
                StringBuilder did = new StringBuilder();
                if (!(Boolean) am.getClass().getMethod("isMasterMute").invoke(am)) { adj.invoke(am, true, 0); did.append("mute "); }
                sh("service call sensor_privacy 9 i32 1"); did.append("sensors ");
                String st = String.valueOf(read("/sys/class/power_supply/battery/status")).trim();
                if (!st.equals("Charging") && !st.equals("Full") && "0".equals(getGlob("low_power"))) { sh("cmd power set-mode 1"); did.append("saver"); }
                state.setProperty("sb", did.toString()); save(state, D + "/gov.state"); log("standby: off " + did);
            } else {
                String did = state.getProperty("sb"); if (did == null) return;
                if (did.contains("mute")) adj.invoke(am, false, 0);
                if (did.contains("sensors") && !slept) sh("service call sensor_privacy 9 i32 0"); // asleep: sleepExit turns them back on
                if (did.contains("saver")) sh("cmd power set-mode 0");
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
            x += (float) Math.cos(ang); y += (float) Math.sin(ang); // 10 px/s in 1 px steps at 10 fps: a glide, not a 10 px hop each second
            float j = (float) (Math.random() - 0.5) * 0.6f; // bounce with a little jitter so the path never repeats
            if (x < x0 || x > x1) { ang = (float) Math.PI - ang + j; x = Math.max(x0, Math.min(x1, x)); }
            if (y < y0 || y > y1) { ang = -ang + j; y = Math.max(y0, Math.min(y1, y)); }
            long age = System.currentTimeMillis() - born; dim = age < 120000 ? 1 : Math.max(0.45f, 1 - (age - 120000) / 600000f * 0.55f);
            // hardware drawn from the cached block bitmap (filtered, sub-pixel), 10 redraws/s
            if (first) invalidate(); else invalidate((int) (Math.min(ox, x) - BX - 2), (int) (Math.min(oy, y) - BY - 2), (int) (Math.max(ox, x) + BX + 2), (int) (Math.max(oy, y) + down + 10));
            ui.postDelayed(this, 100);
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
        String key0() { String b = "/sys/class/power_supply/battery/"; return Math.round(dim * 20) + (top ? "|" + System.currentTimeMillis() / 60000 + "|" + read(b + "capacity") + read(b + "status") : ""); }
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
                Date d = new Date(); String pat = ((java.text.SimpleDateFormat) java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)).toPattern();
                boolean h12 = pat.contains("a"); String t = new java.text.SimpleDateFormat(h12 ? "h:mm" : "HH:mm").format(d);
                p.setTypeface(thin); p.setTextSize(240); float tw = p.measureText(t);
                float ck = seg(ip, 0.22f, 0.75f), sc = 0.92f + 0.08f * ck; fa = ck; c.save(); c.scale(sc, sc, x, y - 40);
                text(c, t, x, y + 40, 240, 0xFFF2F2F2, thin, 0);
                if (h12) { p.setTypeface(reg); p.setTextSize(34); p.setLetterSpacing(0.1f); p.setColor(col(0xFF8A8A8A)); c.drawText(new java.text.SimpleDateFormat("a").format(d).toUpperCase(), x + tw / 2 + 14, y - 100, p); p.setLetterSpacing(0); }
                c.restore(); float dk = seg(ip, 0.42f, 0.88f); fa = dk;
                text(c, new java.text.SimpleDateFormat("EEEE  ·  MMMM d").format(d).toUpperCase(), x, y + 120 + (1 - dk) * 18, 30, 0xFF8A8A8A, reg, 0.22f);
                String b = "/sys/class/power_supply/battery/", st = String.valueOf(read(b + "status")).trim(); int pct = (int) num(String.valueOf(read(b + "capacity")), 0);
                boolean chg = st.equals("Charging") || st.equals("Full");
                String left = System.currentTimeMillis() - lastLeftAt < 600000 ? lastLeft.replace(" \u00b7 ", "").toUpperCase() : "";
                String lbl = pct + "%" + (st.equals("Charging") ? "  ·  CHARGING" : st.equals("Full") ? "  ·  FULL" : "") + (left.isEmpty() || st.equals("Full") ? "" : "  ·  " + left);
                p.setTypeface(reg); p.setTextSize(28); p.setLetterSpacing(0.12f); float lw = p.measureText(lbl); p.setLetterSpacing(0);
                float bk = seg(ip, 0.55f, 0.95f); fa = bk;
                float bw = 58, bh = 28, gap = 16, l = x - (bw + 6 + gap + lw) / 2, by = y + 200 + (1 - bk) * 18, bt = by - 22;
                p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(2.5f); p.setColor(col(0xFF6A6A6A)); c.drawRoundRect(l, bt, l + bw, bt + bh, 9, 9, p);
                p.setStyle(android.graphics.Paint.Style.FILL); c.drawRoundRect(l + bw + 2, bt + 9, l + bw + 6, bt + bh - 9, 2, 2, p);
                p.setColor(col(chg ? 0xFF34D399 : pct <= 15 ? 0xFFFF453A : accent)); c.drawRoundRect(l + 5, bt + 5, l + 5 + (bw - 10) * Math.max(4, pct) / 100f * seg(ip, 0.62f, 1f), bt + bh - 5, 5, 5, p);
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
            byte[] ev = new byte[24]; long downAt = 0, downEv = 0; String pkgAtDown = null; int taskAtDown = -1; boolean warned = false;
            while (true) {
                String path = null;
                File[] es = new File("/sys/class/input").listFiles();
                if (es != null) for (File e : es) if (e.getName().startsWith("event") && devName.equals(read(e + "/device/name"))) path = "/dev/input/" + e.getName();
                if (path == null) { if (!warned) log("AYN button: " + devName + " input not found"); warned = true; try { Thread.sleep(5000); } catch (InterruptedException ie) { return; } continue; }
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
    static final Map<String, Boolean> games = new HashMap<>();
    static final Pattern ENGINE = Pattern.compile("lib/[^/]+/lib(unity|il2cpp|UE4|Unreal|UnrealGame|godot_android|cocos2d\\w*|cocos\\w*|yoyo|gdx|SDL2|fmod|AkSoundEngine|xash|love|renpython|retroarch)\\.so");
    static boolean gameLike(String p) {
        if (p == null || isHome(p) || p.equals("dev.claude.thortuner")) return false;
        if (p.equals(GN) || p.equals(DD) || p.equals(GH) || EMU.matcher(p).find() || hands.contains(p) || user.getProperty(p + ".hz") != null || user.getProperty(p + ".perf") != null) return true;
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
                if (ps != null) for (String p : ps) if (isGame(p) && !p.equals(vis[0]) && !p.equals(vis[1]) && !p.equals(sPkg)) now.add(p);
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
            log("AYN button: closed " + pkg); osd("Closed " + appName(pkg));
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
    static void osd(char kind, String msg) {
        int i = actN % actMsg.length; actTime[i] = String.format("%tR", new Date()); actMsg[i] = msg; actKind[i] = kind; actN++; actAt = System.currentTimeMillis();
        // no redraw here: Thor Manager picks it up on its next 1 s frame (events come in bursts)
    }
    static boolean fontsOk;
    static final Object fontLock = new Object(), pauseGameLock = new Object(); // own locks: pauseGame held the class lock while waiting for the pause screen, whose fonts() needed it = 6 s stall, game never frozen
    static void fonts() throws Exception { synchronized (fontLock) { if (!fontsOk) { Class.forName("android.graphics.Typeface").getMethod("loadPreinstalledSystemFontMap").invoke(null); fontsOk = true; } } }
    static volatile boolean autoDash; static volatile String dashHidden; // dashHidden: hidden by hand, stays black for that game
    static void toggleDash(String dev) {
        if (autoDash) { autoDash = false; dashHidden = blankFor; }
        Dash cur = dash; boolean shown = dashOn && cur != null && !cur.gone; // a stale flag with no view on screen must open, not "close" nothing
        boolean open = dashOn = !shown;
        ui.post(open ? ThorGov::showDash : ThorGov::removeDash);
        if (dev != null) dismissDash(dev); // Odin's own dashboard toggles on the same press (none for the file trigger)
        try { Thread.sleep(300); } catch (InterruptedException e) { return; } // the press's HOME lands on the bottom screen first
        if (!open) afterDash();
        else if (dashOn) { blankFor = null; blankIsActivity = false; String t = visibleTop()[0]; showBlankAsync(t != null && !isHome(t)); }
    }
    // closed: black again if the app on top still wants that, else Cocoon (and gamepad focus back to the game)
    static void afterDash() {
        String top = visibleTop()[0]; boolean game = top != null && !isHome(top);
        if (game && on("bottom_blank") && lastScreen && !recovered.contains(top) && !keepBottom.contains(top) && !usesBottom(top)) {
            blankFor = top; blankIsActivity = false; showBlankAsync(true); log("Thor Manager closed: bottom off for " + top);
        } else { blankFor = null; blankIsActivity = false; removeBlankTask(); if (game) refocusGame(); log("Thor Manager closed"); }
    }
    static void showDash() {
        if (!dashOn) return;
        if (dash != null) dash.gone(); // reopened while the close animation ran
        try {
            fonts();
            Object[] bw = bottomWin(); if (bw == null) throw new IllegalStateException("no bottom display");
            WindowManager wm = (WindowManager) bw[1]; int w = (Integer) bw[2], h = (Integer) bw[3];
            Dash v = new Dash((android.content.Context) bw[0], wm);
            // NOT_FOCUSABLE|IN_SCREEN|NO_LIMITS|HARDWARE_ACCELERATED, OPAQUE
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, 2024, 8 | 256 | 512 | 0x01000000, -1);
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
        if (autoDash) { autoDash = false; if (!close) dashHidden = blankFor; }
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
        if (sPkg == null) return "Idle: no game rendering";
        if (hot()) return "Hot: clocks limited, learning paused";
        String r = curHz + " Hz" + ("set".equals(hzMode) ? "" : "auto".equals(hzMode) ? " (auto)" : "forced".equals(hzMode) ? " (Thor Tuner list)" : " (default; 60/120 in Game settings)");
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
        if (low) { if (cur > BL_LOW) { state.setProperty("bl1", String.valueOf(cur)); save(state, D + "/gov.state"); } write(BL, BL_LOW); }
        else { if (cur == BL_LOW) write(BL, bl1Saved()); if (state.remove("bl1") != null) save(state, D + "/gov.state"); }
    }
    static long bl1Saved() { long r = botRaw(); if (r > 0) return Math.round(r * heatDim * autoDim()); long b = num(state.getProperty("bl1"), 4095); return b > BL_LOW ? b : 4095; } // bottom slider set: Thor Manager lights up to it
    // Thor Tuner's look: OLED black, #0a0a0a cards with #1c1c1c lines, Roboto, mono terminal header with a blinking bar
    static class Dash extends View implements Runnable {
        // OLED: pure black, white elements, grey outlines; green = good (cool, on time, steady), red = bad (hot, late, short)
        static final int WHITE = 0xFFFFFFFF, DIM = 0xFF9A9A9A, MUTE = 0xFF5E5E5E, LINE = 0xFF3A3A3A, CARD = 0xFF000000, OK = 0xFF34D399, WARM = 0xFFFFFFFF, HOT = 0xFFFF453A, ORANGE = 0xFFFF9F0A;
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
            st.setStrokeWidth(9 * s); st.setStrokeCap(android.graphics.Paint.Cap.ROUND); st.setColor(0xFF1D1D1D); c.drawArc(arcR, 135, 270, false, st);
            if (v > 0.003f) { st.setColor(col | 0xFF000000); c.drawArc(arcR, 135, 270 * v, false, st); } /* grad() colours carry no alpha byte */ st.setStrokeCap(android.graphics.Paint.Cap.BUTT); }
        final WindowManager wm; final android.graphics.Paint p = new android.graphics.Paint(), st = new android.graphics.Paint();
        float open, s = 1; long dataAt, touchAt = System.currentTimeMillis(); boolean gone, dim, waking; int pressed = -1, n, tab; // tab 1 = game settings
        final float[][] hits = new float[160][]; int hn; // touch targets laid out by the last onDraw: l, t, r, b, id
        float ty; // current draw offset (translate) so touch targets match what is drawn
        int drag = -1, briShown = -1, botShown = -1, ledShown2 = -1, volShown = -1, satShown = -1, volMaxV = 15; float slL, slW; long dragAt; // sliders: 130 brightness, 131 volume, 132 saturation
        void reg(float l, float t, float r, float b, int id) { if (hn < hits.length) hits[hn++] = new float[]{l, t + ty, r, b + ty, id};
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
                MONO = font("JetBrainsMono-Regular.ttf", 0); MONOB = font("JetBrainsMono-Bold.ttf", 0);
            }
            p.setAntiAlias(true); st.setAntiAlias(true); st.setStyle(android.graphics.Paint.Style.STROKE);
            setOnTouchListener((v, e) -> { // buttons react on touch, act on release over the same button; all else is swallowed
                int a = e.getActionMasked(), b = hit(e.getX(), e.getY());
                if (a == 0) { touchAt = System.currentTimeMillis(); waking = dim; if (waking) { kick(); return true; } } // run() sees the fresh touch and restores the backlight // a tap on a dim screen only wakes it
                if (waking) return true;
                try { // sliders: follow the finger from touch-down to release
                    if (a == 0 && (b >= 130 && b <= 133 || b == 135 || b == 138 || b == 288)) drag = b;
                    if (drag >= 0 && (a == 0 || a == 2 || a == 1)) { slide(drag, e.getX(), a == 0); if (a == 1) drag = -1; kick(); return true; }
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
                if (jn) { if (v != briShown) { briShown = v; reqBri = v; } } else if (v != botShown) { botShown = v; reqBot = v; } return; }
            if (down) { int fm = fanMan(), v = id == 130 ? briShown : id == 131 ? volShown : id == 133 ? (fm >= 0 ? fm : fanPctOf(Math.max(0, fanWritten))) : satShown, mx = id == 130 ? 255 : id == 131 ? volMaxV : id == 133 ? 100 : 200;
                dragX0 = ex; dragF0 = v < 0 || mx <= 0 ? 0 : Math.min(1, v / (float) mx); if (id == 133) fanShown = v; return; }
            float f = Math.max(0, Math.min(1, dragF0 + (ex - dragX0) / slW));
            if (id == 130) { int v = Math.max(1, Math.round(f * 255)); if (v != briShown) { briShown = v; reqBri = v; } } // 1: never fully black
            else if (id == 131) { int v = Math.round(f * volMaxV); if (v != volShown) { volShown = v; reqVol = v; } }
            else if (id == 133) { int v = Math.round(f * 20) * 5; if (v != fanShown || fanMan() < 0) { fanShown = v; reqFan = v; } } // 0-100 % in 5 % steps
            else { int v = Math.round(f * 40) * 5; if (v != satShown) { satShown = v; reqSat = v; } } // 0-200 % in 5 % steps
        }
        // 0 Close, 1 Hide, 2 tab, 3 Restart, 100-102 Auto/60/120 Hz, 110-113 resolution, 120-122 clocks, 4-7 Pause/Screenshot/Clip/Guide, 130-133 brightness/volume/saturation/fan cards (drag), 134 fan Automatic, 135 power limit (drag), 136 power limit Off, 140-143 FPS cap, 170-195 controls + speaker sound, 200-219 screen filters, 150-153 game settings pages, 160-163 Adaptive HDR
        int hit(float x, float y) { for (int i = 0; i < hn; i++) { float[] h = hits[i]; if (x >= h[0] && x <= h[2] && y >= h[1] && y <= h[3]) return (int) h[4]; } return -1; }
        void press(int b) {
            flashId = b; flashAt = System.currentTimeMillis(); animUntil = flashAt + 440; if (ctx != null) tick(ctx);
            if (b < 2) { dashButton(b == 0); return; }
            if (b == 2) { tab ^= 1; // Game settings pause the game while open (user 2026-12-11) and resume it when you go back
                if (tab == 1 && sPkg != null && !wantPause) { autoPause = true; requestPause(true, "Game settings opened"); } else if (tab == 0 && autoPause) requestPause(false, "left Game settings");
                return; }
            if (b >= 150 && b <= 157) { sub = b - 150; galView = null; return; }
            if (b >= 260 && b < 268) { List<String> g = galFiles; if (b - 260 < g.size()) { String f = g.get(b - 260); if (f.endsWith(".mp4")) new Thread(() -> playClip(f)).start(); else { galView = f; galLoad(f); } } return; }
            if (b == 269) { galView = null; return; }
            if (b == 268 || b == 270) { List<String> g = galFiles; int i = g.indexOf(galView), j = i + (b == 270 ? 1 : -1); while (j >= 0 && j < g.size() && g.get(j).endsWith(".mp4")) j += b == 270 ? 1 : -1;
                if (i >= 0 && j >= 0 && j < g.size()) { galView = g.get(j); galLoad(galView); } return; }
            if (b == 4) { boolean w = !wantPause; if (w) autoPause = false; requestPause(w, w ? "Pause button" : "Resume button"); return; }
            if (b == 5) { new Thread(ThorGov::screenshot, "shot").start(); return; } // straight away, not on the next governor tick
            if (b == 6) { if ("on".equals(user.getProperty("replay", "off"))) clipSave = true; else reqQ.add(new String[]{null, "replay", "on"}); return; }
            if (b == 134) { reqFan = -1; return; } // fan back to Automatic (works without a game too)
            if (b == 137 || b == 139) { String k = b == 137 ? "brij" : "bria"; reqQ.add(new String[]{sPkg, k, "1".equals(bset(k)) ? "0" : "1"}); return; } // Join / Auto brightness (saved per game, or for outside games)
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
            else if (b >= 192 && b <= 195) reqQ.add(new String[]{pkg, "audio", new String[]{"std", "bass", "voice", "night"}[b - 192]});
            else if (b >= 160 && b < 164) reqHdr = new String[]{pkg, HDRN[b - 160]};
            else if (b >= 100 && b <= 104) { int o = b - 100; // frame rate: Hz (live) and the fps cap (next launch) together
                if (!FR_FPS[o].equals(user.getProperty(pkg + ".fps", "off"))) reqQ.add(new String[]{pkg, "fps", FR_FPS[o]});
                String hv = FR_HZ[o]; if (sPkg != null) reqHz = hv.equals("auto") ? AUTO : Integer.parseInt(hv); else reqCfg = new String[]{pkg, "hz", hv}; }
            else if (b >= 100 && b < 130) { int r = (b - 100) / 10, o = (b - 100) % 10;
                if (r == 0) { if (sPkg != null) reqHz = o == 0 ? AUTO : Integer.parseInt(SV[0][o]); else reqCfg = new String[]{pkg, "hz", SV[0][o]}; }
                else reqCfg = new String[]{pkg, SK[r], SV[r][o]}; }
        }
        void gone() { if (gone) return; gone = true; if (autoPause && wantPause) requestPause(false, "Thor Manager closed"); if (dim) { dim = false; backlight(false); } ui.removeCallbacks(this); try { wm.removeView(this); } catch (Throwable t) {} if (dash == this) dash = null; }
        public void run() {
            if (gone) return;
            long ms = System.currentTimeMillis(); boolean fast = false;
            float want = dashOn ? 1 : 0;
            boolean d = dashOn && ms - touchAt > 15000; // untouched 15 s: dim (OLED burn-in, heat); a tap brings it back
            if (d != dim) { dim = d; backlight(d); }
            else if (dim && num(read(BL), BL_LOW) != BL_LOW) backlight(true); // Android re-applied the brightness: dim again
            if (open != want) { if (open == 0 && want == 1) openAt = ms; open = want > open ? Math.min(1, open + 0.12f) : Math.max(0, open - 0.16f); setAlpha(1 - (1 - open) * (1 - open)); fast = true; }
            if (!dashOn && open <= 0) { gone(); return; }
            if (ms - dataAt >= 900) { refresh(); dataAt = ms; } // values jump once a second: easing them ran 60 fps most of the time in games (~20% of a core)
            if (!dim && (ms < animUntil || ms - actAt < 360 || ms - openAt < 450)) fast = true; // 60 fps only while something moves
            invalidate();
            // steady state: 1 frame/s, aligned to the second so the clock and cursor blink stay in step; 60 fps only while fading
            ui.postDelayed(this, fast ? 16 : dim ? 5000 - ms % 1000 : ms - touchAt < 4000 ? 250 : 1000 - ms % 1000); // just touched: 4 frames/s so taps show at once; idle: 1/s; dimmed: 1 per 5 s // dim (~1.5% backlight): a frame per 5 s
        }
        boolean refresh() { // sysfs reads only here, not per animation frame; true = a clock or cap moved (animate)
            boolean moved = false;
            for (int i = 0; i < 4 && i < doms.size(); i++) { Dom d = doms.get(i); long c0 = cur[i], k0 = capK[i]; cur[i] = d.gpu ? num(read(KGSL + "gpuclk"), 0) / 1000000 : num(read(CPUF + d.name.substring(3) + "/scaling_cur_freq"), 0) / 1000;
                // the limit the kernel enforces, read with the clock: the two always agree
                capK[i] = d.gpu ? d.f[Math.max(0, Math.min(d.top, d.f.length - 1 - (int) Math.max(num(read(KGSL + "max_pwrlevel"), 0), num(read(KGSL + "thermal_pwrlevel"), 0))))] / 1000000 : num(read(CPUF + d.name.substring(3) + "/scaling_max_freq"), 0) / 1000;
                if (k0 != capK[i] || Math.abs(c0 - cur[i]) * (d.gpu ? 1e6 : 1e3) > d.f[d.top] * 0.06) moved = true; } // small wobble: just redraw, no animation
            tHist[tN++ % tHist.length] = Math.max(cpuT, gpuT); // the hottest, as the TEMPERATURE tile shows
            if (tab == 1 && drag < 0 && System.currentTimeMillis() - dragAt > 1500) { // show the real values (volume keys, Android, heat dim)
                try { int b = briGet(); if (b >= 0) briShown = b; botShown = botLevel(); int vm = volGet(true); if (vm > 0) volMaxV = vm; int v = volGet(false); if (v >= 0) volShown = v; if (satCur < 0) satCur = satDef(); satShown = satCur; } catch (Throwable t) {}
            }
            if (n++ % 2 == 0) {
                String b = "/sys/class/power_supply/battery/";
                String chg = read(b + "status"); // + = charging (the figure is then charge power, not what the Thor draws), - = on battery
                batt = num(read(b + "capacity"), 0) + "%" + battLeft(chg, num(read(b + "charge_counter"), -1), num(read(b + "charge_full"), -1), Math.abs(num(read(b + "current_now"), 0))); lastLeft = batt.substring(batt.indexOf('%') + 1); lastLeftAt = System.currentTimeMillis();
                watt = (chg != null && chg.startsWith("Charging") ? "+" : chg != null && chg.startsWith("Full") ? "" : "−") + String.format("%.1f W", Math.abs(num(read(b + "current_now"), 0) * (double) num(read(b + "voltage_now"), 0)) / 1e12);
                btemp = num(read(b + "temp"), 0) / 10;
                // used / installed: MemTotal (~15 GB) leaves out kernel/firmware reserves, so the total rounds up to the 2 GB chip size (16)
                long[] m = memInfo(); ramUse = m[0] > 0 ? 100.0 * (m[0] - m[1]) / m[0] : 0;
                ram = String.format("%.1f/%d GB", (m[0] - m[1]) / 1048576.0, (int) Math.ceil(m[0] / 1048576.0 / 2) * 2);
                ddr = num(read("/sys/devices/system/cpu/bus_dcvs/DDR/cur_freq"), 0) / 1000 + (ddrLvl > 0 ? "+" : "") + " MHz"; // + = our floor is up
            }
            return moved;
        }
        float tx(android.graphics.Canvas c, String t, float x, float y, float size, int col, android.graphics.Typeface tf) { p.setTypeface(tf); p.setTextSize(size * s); p.setColor(col); c.drawText(t, x, y, p); return p.measureText(t); }
        float tw(String t, float size, android.graphics.Typeface tf) { p.setTypeface(tf); p.setTextSize(size * s); return p.measureText(t); }
        float txR(android.graphics.Canvas c, String t, float r, float y, float size, int col, android.graphics.Typeface tf) { float w = tw(t, size, tf); tx(c, t, r - w, y, size, col, tf); return w; }
        String fit(String t, float size, android.graphics.Typeface tf, float max) { if (tw(t, size, tf) <= max) return t; while (t.length() > 1 && tw(t + "\u2026", size, tf) > max) t = t.substring(0, t.length() - 1); return t + "\u2026"; }
        void rr(android.graphics.Canvas c, float l, float t, float r, float b, float rad, int fill, int line) {
            p.setColor(fill); c.drawRoundRect(l, t, r, b, rad * s, rad * s, p);
            if (line != 0) { st.setColor(line); st.setStrokeWidth(1.5f * s); c.drawRoundRect(l, t, r, b, rad * s, rad * s, st); }
        }
        // tool icons: p pause bars, r resume (play), c camera, o record (filled red while instant replay records)
        void tool(android.graphics.Canvas c, char k, float cx, float cy, float w, int col, boolean live) {
            p.setColor(col); st.setColor(col); st.setStrokeWidth(2.4f * s); float h = w / 2;
            if (k == 'p') { c.drawRoundRect(cx - h * 0.7f, cy - h * 0.8f, cx - h * 0.2f, cy + h * 0.8f, 2 * s, 2 * s, p); c.drawRoundRect(cx + h * 0.2f, cy - h * 0.8f, cx + h * 0.7f, cy + h * 0.8f, 2 * s, 2 * s, p); }
            else if (k == 'r') { path.reset(); path.moveTo(cx - h * 0.55f, cy - h * 0.8f); path.lineTo(cx + h * 0.8f, cy); path.lineTo(cx - h * 0.55f, cy + h * 0.8f); path.close(); c.drawPath(path, p); }
            else if (k == 'c') { c.drawRoundRect(cx - h, cy - h * 0.6f, cx + h, cy + h * 0.75f, 4 * s, 4 * s, st); c.drawCircle(cx, cy + h * 0.08f, h * 0.36f, st); c.drawRect(cx - h * 0.35f, cy - h * 0.82f, cx + h * 0.35f, cy - h * 0.6f, p); }
            else { if (live) { p.setColor(HOT); c.drawCircle(cx, cy, h * 0.5f, p); } st.setColor(live ? HOT : col); c.drawCircle(cx, cy, h * 0.82f, st); }
        }
        void card(android.graphics.Canvas c, float l, float t, float r, float b, String title) {
            long gk = (long) t << 20 | (long) b; android.graphics.Shader sh0 = cardSh.get(gk);
            if (sh0 == null) { sh0 = new android.graphics.LinearGradient(0, t, 0, b, new int[]{0xFF111111, 0xFF0A0A0A}, null, android.graphics.Shader.TileMode.CLAMP); cardSh.put(gk, sh0); }
            p.setShader(sh0); c.drawRoundRect(l, t, r, b, 18 * s, 18 * s, p); p.setShader(null);
            st.setColor(0xFF222222); st.setStrokeWidth(1.5f * s); c.drawRoundRect(l, t, r, b, 18 * s, 18 * s, st);
            p.setColor(ACC); c.drawRoundRect(l + 18 * s, t + 19 * s, l + 22 * s, t + 35 * s, 2 * s, 2 * s, p);
            p.setLetterSpacing(0.16f); tx(c, title, l + 30 * s, t + 32 * s, 14, DIM, R6); p.setLetterSpacing(0);
        }
        float chip(android.graphics.Canvas c, float r, float y, String label, String val, int vc) { return chip(c, r, y, label, val, vc, 17); }
        float chip(android.graphics.Canvas c, float r, float y, String label, String val, int vc, float fs) { // pill, right-aligned at r; returns its left edge
            float lw = label.isEmpty() ? 0 : tw(label + " ", fs, R4), vw = tw(val, fs, R6), l = r - lw - vw - 30 * s, h = fs * 1.05f;
            rr(c, l, y - h * 1.45f * s, r, y + h * 0.65f * s, 20, 0xFF000000, LINE);
            if (lw > 0) tx(c, label + " ", l + 15 * s, y, fs, DIM, R4);
            tx(c, val, l + 15 * s + lw, y, fs, vc, R6);
            return l;
        }
        void seg(android.graphics.Canvas c, float l, float t, float r, float b, float y, String txt, boolean on, int id) {
            reg(l, t, r, b, id); boolean down = pressed == id;
            rr(c, l, t, r, b, 14, on ? ACC : down ? 0xFF1A1A1A : 0xFF0D0D0D, on ? 0 : 0xFF262626);
            float w = tw(txt, 24, R7); tx(c, txt, (l + r) / 2 - w / 2, y, 24, on ? INK : WHITE, R7);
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
            int n = SUBS.length; float t0 = 84 * s, b0 = 160 * s, sw = (R - L) / n, in = 6 * s;
            rr(c, L, t0, R, b0, 38, TRACK, 0); // segmented control: one track, the open page's pill slides (spring)
            float px = spring(-1, L + slotOf(Math.max(0, sub)) * sw);
            for (int j = 0; j < n; j++) { int i = ORD[j]; if (pressed == 150 + i && i != sub) rr(c, L + j * sw + in, t0 + in, L + (j + 1) * sw - in, b0 - in, 32, SEG_DOWN, 0); }
            rr(c, px + in, t0 + in, px + sw - in, b0 - in, 32, ACC, 0);
            for (int j = 0; j < n; j++) { int i = ORD[j];
                float l = L + j * sw; boolean on = Math.abs(px - l) < sw / 2;
                String nm = fit(SUBS[i], 22, R7, sw - 16 * s); tx(c, nm, l + sw / 2 - tw(nm, 22, R7) / 2, (t0 + b0) / 2 + 8 * s, 22, on ? INK : DIM, R7); reg(l, t0, l + sw, b0, 150 + i);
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
        static final int TRACK = 0xFF151515, SEG_DOWN = 0xFF242424, DIVIDE = 0xFF2A2A2A;
        boolean rowDim; // next choiceRow drawn greyed out, no taps (e.g. frame generation that can't run in this game)
        boolean[] segOff; // next choiceRow: these choices greyed out, no taps (frame rate while frame generation runs)
        void choiceRow(android.graphics.Canvas c, float L, float R, float y, String title, String hint, int hc, String[] mains, String[] subs, boolean[] on, int id0) {
            boolean dim = rowDim; rowDim = false; boolean[] so = segOff; segOff = null;
            if (title != null) rowHead(c, L, R, y + 22 * s, title, hint, dim ? MUTE : hc, dim);
            int n = mains.length, cnt = 0, sel = -1; float t = y + 36 * s, b = y + 100 * s, bw = (R - L) / n, in = 5 * s;
            for (int o = 0; o < n; o++) if (on[o]) { cnt++; sel = o; }
            rr(c, L, t, R, b, 20, dim ? 0xFF0C0C0C : TRACK, 0);
            float px = cnt == 1 ? spring(id0, L + sel * bw) : -1; // one choice lit: the pill slides there (spring)
            for (int o = 0; o < n; o++) { float l = L + o * bw; // pressed segment, then dividers that don't touch the pill
                if (!dim && !(so != null && so[o]) && pressed == id0 + o && !(cnt == 1 && o == sel)) rr(c, l + in, t + in, l + bw - in, b - in, 16, SEG_DOWN, 0);
                if (o > 0 && !(on[o] || on[o - 1]) && (cnt != 1 || Math.abs(px - l) > bw * 0.6 && Math.abs(px + bw - l) > bw * 0.6)) { p.setColor(DIVIDE); c.drawRect(l - s, t + 18 * s, l + s, b - 18 * s, p); } }
            int pill = dim ? 0xFF2A2A2A : ACC;
            if (cnt == 1) rr(c, px + in, t + in, px + bw - in, b - in, 16, pill, 0); else for (int o = 0; o < n; o++) if (on[o]) { float l = L + o * bw; rr(c, l + in, t + in, l + bw - in, b - in, 16, pill, 0); }
            for (int o = 0; o < n; o++) {
                float l = L + o * bw; int id = id0 + o; boolean lit = !dim && (cnt == 1 ? Math.abs(px - l) < bw / 2 : on[o]);
                boolean two = subs != null && subs[o] != null && !subs[o].isEmpty();
                boolean x = so != null && so[o] && !lit;
                int mc = dim || x ? MUTE : lit ? INK : WHITE, sc = dim || x ? 0xFF3A3A3A : lit ? (INK == 0xFF000000 ? 0xFF4A4A4A : 0xFFDDDDDD) : DIM;
                String mn = fit(mains[o], 24, R7, bw - 20 * s); tx(c, mn, l + bw / 2 - tw(mn, 24, R7) / 2, two ? t + 30 * s : (t + b) / 2 + 8 * s, 24, mc, R7);
                if (two) { String sl = fit(subs[o], 15, R4, bw - 20 * s); tx(c, sl, l + bw / 2 - tw(sl, 15, R4) / 2, t + 53 * s, 15, sc, R4); }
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
        void picturePage(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            boolean jn = "1".equals(bset("brij")), au = "1".equals(bset("bria"));
            String per = (sPkg != null ? "Saved for this game" : "No game open: these are the settings outside games") + (jn ? " \u00b7 one slider moves both screens" : "") + (au ? " \u00b7 Auto: both screens dim as the Thor heats up" : "");
            tx(c, fit(per, 19, R4, R - L), L + 4 * s, 208 * s, 19, sPkg != null ? OK : DIM, R4);
            float w3 = (R - L - 24 * s) / 3, a2 = L + w3 + 12 * s, a3 = a2 + w3 + 12 * s; int bs = jn ? briShown : botShown;
            slCard(c, L, L + w3, 222 * s, 130, "Top", "", briShown, 255, briShown < 0 ? "-" : Math.round(Math.min(1, briShown / 255f) * 100) + "%", false, 137, "Join", jn, 140);
            slCard(c, a2, a2 + w3, 222 * s, 138, "Bottom", "", bs, 255, bs < 0 ? "-" : Math.round(Math.min(1, bs / 255f) * 100) + "%", false, 139, "Auto", au, 140);
            slCard(c, a3, R, 222 * s, 132, "Colour", "", satShown, 200, satShown < 0 ? "-" : satShown + "%", false, 0, null, false, 140);
            if (!game) { String t = "Open a game to set its Adaptive HDR and screen filter"; tx(c, t, (L + R) / 2 - tw(t, 24, R6) / 2, 600 * s, 24, MUTE, R6); return; }
            String hv = user.getProperty(pkg + ".hdr", "off"); int hs = Math.max(0, Arrays.asList(HDRN).indexOf(hv));
            String hh = hs == 0 ? "Off (recommended): HDR adds GPU work, can cost fps in emulators" : !pkg.equals(sPkg) ? "Saved for this game" : hdrR > 1.05 ? String.format("On: highlights up to x%.1f, colour +%d%%", hdrR, (int) Math.round(hdrS * 100)) : "Starting";
            choiceRow(c, L, R, 384 * s, "Adaptive HDR", hh, OK, HDRL, null, one(4, hs), 160);
            String v = user.getProperty(pkg + ".flt", "off"); int sel = Math.max(0, Arrays.asList(FN).indexOf(v));
            rowHead(c, L, R, 528 * s, "Screen filter", pkg.equals(sPkg) ? "Saved for this game, applied live" : "Saved for this game", OK);
            float tw0 = (R - L - 9 * 8 * s) / 10, th = 112 * s;
            for (int o = 0; o < FN.length; o++) {
                float l = L + o % 10 * (tw0 + 8 * s), t = (542 + o / 10 * 120) * s, r = l + tw0, b = t + th; boolean on = o == sel, down = pressed == 200 + o;
                rr(c, l, t, r, b, 16, down ? 0xFF1A1A1A : 0xFF0B0B0B, on ? 0 : LINE);
                preview(c, FN[o], l + 7 * s, t + 7 * s, r - 7 * s, t + 64 * s);
                String nm = fit(FL[o], 17, R7, tw0 - 10 * s); tx(c, nm, (l + r) / 2 - tw(nm, 17, R7) / 2, b - 16 * s, 17, WHITE, R7);
                if (on) { st.setColor(WHITE); st.setStrokeWidth(4 * s); c.drawRoundRect(l, t, r, b, 16 * s, 16 * s, st); }
                reg(l, t, r, b, 200 + o);
            }
            tx(c, fit(FL[sel] + ": " + fd(FN[sel]) + (fltHasPattern(FN[sel]) ? ". Pattern overlay: composited by the display, no FPS cost" : sel > 0 ? ". Colour only: free" : ""), 20, R4, R - L - 8 * s), L + 4 * s, 810 * s, 20, DIM, R4);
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
                rr(c, l, t, r, b, 16, down ? 0xFF1A1A1A : 0xFF0B0B0B, o == sel ? 0 : LINE);
                p.setColor(0xFF000000 | LC[o]); c.drawCircle((l + r) / 2, t + 44 * s, 26 * s, p);
                String nm = fit(LCN[o], 17, R7, tw0 - 10 * s); tx(c, nm, (l + r) / 2 - tw(nm, 17, R7) / 2, b - 16 * s, 17, WHITE, R7);
                if (o == sel) { st.setColor(WHITE); st.setStrokeWidth(4 * s); c.drawRoundRect(l, t, r, b, 16 * s, 16 * s, st); }
                reg(l, t, r, b, 290 + o);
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
            if (fltPx(f, 0, 0, 9999, 9999) > fltPx(f, 4992, 4992, 9999, 9999)) { p.setShader(new android.graphics.RadialGradient((l + r) / 2, (t + b) / 2, (r - l) * .75f, new int[]{0, 0, 0xA0000000}, new float[]{0, .55f, 1}, android.graphics.Shader.TileMode.CLAMP)); c.drawRect(l, t, r, b, p); p.setShader(null); }
            c.restore();
        }
        void soundPage(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            tx(c, fit(sPkg != null ? "Saved for this game" : "No game open: volume is the system setting", 19, R4, R - L), L + 4 * s, 208 * s, 19, sPkg != null ? OK : DIM, R4);
            slCard(c, L, R, 222 * s, 131, "Volume", "Media", volShown, volMaxV, volShown < 0 || volMaxV <= 0 ? "-" : Math.round(Math.min(1, volShown / (float) volMaxV) * 100) + "%", false);
            if (!game) { String t = "Open a game to set its speaker sound"; tx(c, t, (L + R) / 2 - tw(t, 24, R6) / 2, 560 * s, 24, MUTE, R6); return; }
            String a = gget(pkg, "audio", "std");
            choiceRow(c, L, R, 440 * s, "Speaker sound", "Speakers only, headphones are left alone", OK, new String[]{"Standard", "Bass", "Voice", "Night"},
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
            String note = off ? "Drag to set a limit" : live2 && now0 > 0 ? String.format("Now %.1f W", now0) : "On battery";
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
            choiceRow(c, L, R, 190 * s, "Instant replay", rp ? (sPkg != null ? "Recording this game (720p, no sound)" : "Records while a game runs") : "Off: nothing is recorded", OK, new String[]{"Off", "On"},
                new String[]{"Nothing recorded", "Keeps the last 20-40 s"}, one(2, rp ? 1 : 0), 190);
            float m = (L + R) / 2, t = 350 * s, b = 486 * s;
            for (int i = 0; i < 2; i++) {
                float l = i == 0 ? L : m + 6 * s, r = i == 0 ? m - 6 * s : R; int id = 5 + i; boolean en = i == 0 || rp && sPkg != null, down = pressed == id;
                rr(c, l, t, r, b, 20, down ? 0xFF1A1A1A : 0xFF0B0B0B, en ? WHITE : LINE);
                String a = i == 0 ? "Screenshot" : "Save clip", sb = i == 0 ? "Top screen" : !rp ? "Turn on instant replay first" : sPkg == null ? "Only while a game runs" : "The last 20-40 s";
                tx(c, a, (l + r) / 2 - tw(a, 30, R7) / 2, t + 62 * s, 30, en ? WHITE : MUTE, R7); tx(c, sb, (l + r) / 2 - tw(sb, 19, R4) / 2, t + 100 * s, 19, DIM, R4);
                if (en) reg(l, t, r, b, id);
            }
            String[] info = {"Screenshots go to Pictures/Screenshots, clips to Movies (both show in the gallery).", "Instant replay uses the hardware video encoder, so it costs little. Android 13 can't record game sound.",
                "Pause, Screenshot and Save clip are also on the monitor page."};
            for (int i = 0; i < info.length; i++) tx(c, fit(info[i], 20, R4, R - L - 8 * s), L + 4 * s, (540 + i * 34) * s, 20, DIM, R4);
            String ls = lastSaved; if (ls != null) tx(c, fit("Last saved: " + ls, 22, R6, R - L - 8 * s), L + 4 * s, 680 * s, 22, OK, R6);
        }
        // GALLERY (v5.0, user 2026-12-11): only this game's screenshots and clips, newest first. A shot opens right here (Prev / Next);
        // a clip opens in the video player on this screen. Everything (all games, share) is in the Thor Tuner app's Gallery.
        void galleryPage(android.graphics.Canvas c, float L, float R, String pkg, boolean game) {
            if (!game) { String t = "Open a game to see its screenshots and clips"; tx(c, t, (L + R) / 2 - tw(t, 26, R6) / 2, 520 * s, 26, MUTE, R6); return; }
            long now = System.currentTimeMillis();
            if (!pkg.equals(galFor) || now - galAt > 8000) { galFor = pkg; galAt = now; new Thread(() -> galScan(pkg)).start(); }
            List<String> g = galFiles; String v = galView;
            if (v != null) { // viewer
                android.graphics.Bitmap b = galBig; float t = 196 * s, bt = 770 * s;
                rr(c, L, t, R, bt, 18, 0xFF050505, LINE);
                if (b != null && v.equals(galBigFor)) { float sc = Math.min((R - L - 16 * s) / b.getWidth(), (bt - t - 16 * s) / b.getHeight()), w = b.getWidth() * sc, h = b.getHeight() * sc, l = (L + R - w) / 2, tp = (t + bt - h) / 2;
                    c.save(); path.reset(); path.addRoundRect(l, tp, l + w, tp + h, 12 * s, 12 * s, android.graphics.Path.Direction.CW); c.clipPath(path); c.drawBitmap(b, null, new android.graphics.RectF(l, tp, l + w, tp + h), p); c.restore(); }
                else { String m = "Loading"; tx(c, m, (L + R) / 2 - tw(m, 24, R6) / 2, (t + bt) / 2, 24, MUTE, R6); }
                int i = g.indexOf(v); String nm = new File(v).getName().replace("ThorTuner_", "").replace(".png", "");
                tx(c, fit((i + 1) + " of " + g.size() + "  \u00b7  " + nm, 19, R4, R - L), L + 4 * s, 806 * s, 19, DIM, R4);
                float bw = (R - L - 24 * s) / 3, y0 = 820 * s, y1 = 866 * s;
                String[] lb = {"\u2039 Previous", "Back to gallery", "Next \u203a"};
                for (int k = 0; k < 3; k++) { float l = L + k * (bw + 12 * s); boolean dn = pressed == 268 + k; rr(c, l, y0, l + bw, y1, 14, dn ? 0xFF1A1A1A : CARD, LINE); tx(c, lb[k], l + bw / 2 - tw(lb[k], 20, R7) / 2, (y0 + y1) / 2 + 7 * s, 20, WHITE, R7); reg(l, y0, l + bw, y1, 268 + k); }
                return;
            }
            int shots = 0, clips = 0; for (String f : g) if (f.endsWith(".mp4")) clips++; else shots++;
            rowHead(c, L, R, 216 * s, gameTitle(pkg), shots + " screenshot" + (shots == 1 ? "" : "s") + " \u00b7 " + clips + " clip" + (clips == 1 ? "" : "s"), DIM);
            if (g.isEmpty()) { String[] t = {"Nothing captured in this game yet.", "Screenshot and Save clip are on the monitor page and in Capture."};
                for (int k = 0; k < 2; k++) tx(c, t[k], (L + R) / 2 - tw(t[k], 24, R4) / 2, (480 + k * 44) * s, 24, MUTE, R4); return; }
            float gw = (R - L - 3 * 14 * s) / 4, gh = gw * 9 / 16;
            for (int k = 0; k < Math.min(8, g.size()); k++) {
                String f = g.get(k); float l = L + k % 4 * (gw + 14 * s), t = 240 * s + k / 4 * (gh + 60 * s), r = l + gw, b = t + gh; boolean dn = pressed == 260 + k;
                rr(c, l, t, r, b, 14, 0xFF0B0B0B, LINE);
                android.graphics.Bitmap th = galThumbs.get(f);
                if (th != null) { c.save(); path.reset(); path.addRoundRect(l, t, r, b, 14 * s, 14 * s, android.graphics.Path.Direction.CW); c.clipPath(path); c.drawBitmap(th, null, new android.graphics.RectF(l, t, r, b), p); c.restore(); }
                if (dn) { p.setColor(0x55FFFFFF); c.drawRoundRect(l, t, r, b, 14 * s, 14 * s, p); }
                if (f.endsWith(".mp4")) { float cx = (l + r) / 2, cy = (t + b) / 2; p.setColor(0x99000000); c.drawCircle(cx, cy, 30 * s, p); p.setColor(WHITE); path.reset(); path.moveTo(cx - 9 * s, cy - 14 * s); path.lineTo(cx + 15 * s, cy); path.lineTo(cx - 9 * s, cy + 14 * s); path.close(); c.drawPath(path, p); }
                String when = new java.text.SimpleDateFormat("d MMM, HH:mm").format(new Date(new File(f).lastModified()));
                tx(c, (f.endsWith(".mp4") ? "Clip \u00b7 " : "") + when, l + 4 * s, b + 30 * s, 18, DIM, R4);
                reg(l, t, r, b, 260 + k);
            }
            if (g.size() > 8) { String m = "+" + (g.size() - 8) + " more in the Thor Tuner app's Gallery"; tx(c, m, L + 4 * s, 806 * s, 19, MUTE, R4); }
        }
        int fanShown = -1;
        static final String[] PADV = {"auto", "xbox", "nintendo"}, GYV = {"off", "low", "med", "high"}, XHV = {"off", "dot", "cross", "circle"};
        void controlsPage(android.graphics.Canvas c, float L, float R, String pkg) {
            String pv = gget(pkg, "pad", "auto");
            choiceRow(c, L, R, 190 * s, "Button layout", padShown >= 0 && pkg.equals(sPkg) ? "Now: " + padName(padShown) : "Saved for this game", OK, new String[]{"Auto", "Xbox / PS5", "Nintendo"},
                new String[]{"Nintendo for its emulators", "Bottom button confirms", "As printed"}, one(3, Math.max(0, Arrays.asList(PADV).indexOf(pv))), 170);
            rowNote(c, L, R, 190 * s, "Which face button confirms. Auto uses Nintendo layout in Nintendo emulators. Recommended: Auto");
            String tb = gget(pkg, "turbo", ""); boolean[] ton = new boolean[6]; for (int i = 0; i < 6; i++) ton[i] = ("," + tb + ",").contains("," + TB_N[i] + ",");
            choiceRow(c, L, R, 358 * s, "Turbo", tb.isEmpty() ? "Hold a picked button to repeat it" : "Hold to repeat, about 12 presses a second", OK, TB_N, null, ton, 173);
            rowNote(c, L, R, 358 * s, "Only for games that need button mashing. Recommended: none");
            String g = gget(pkg, "gyro", "off"); boolean l2 = "1".equals(gget(pkg, "gyrol2", "0")); float gy = 526 * s;
            choiceRow(c, L, R, gy, "Gyro aim", "", OK, new String[]{"Off", "Low", "Medium", "High"}, new String[]{"", "Tilt to aim", "Tilt to aim", "Tilt to aim"}, one(4, Math.max(0, Arrays.asList(GYV).indexOf(g))), 180);
            rowNote(c, L, R, gy, "Tilting the Thor moves the right stick. Keeps the motion sensor on (a little battery). Recommended: Off");
            { String pl = "Only while L2 is held"; float pw = tw(pl, 19, R6) + 40 * s, pr = R, pt = gy - 12 * s, pb = gy + 26 * s; boolean down = pressed == 184; // toggle in the row header
              rr(c, pr - pw, pt, pr, pb, 19, l2 ? (down ? 0xFFBDBDBD : WHITE) : down ? 0xFF1A1A1A : 0xFF0B0B0B, l2 ? 0 : 0xFF5A5A5A);
              tx(c, pl, pr - pw + 20 * s, (pt + pb) / 2 + 7 * s, 19, l2 ? 0xFF000000 : WHITE, R6); reg(pr - pw, pt - 10 * s, pr, pb + 2 * s, 184);
              tx(c, "Experimental", L + 4 * s + tw("Gyro aim   ", 26, R7), gy + 24 * s, 18, MUTE, R4); }
            String x = gget(pkg, "xhair", "off");
            choiceRow(c, L, R, 694 * s, "Crosshair", "Centre of the top screen", OK, new String[]{"Off", "Dot", "Cross", "Circle"}, null, one(4, Math.max(0, Arrays.asList(XHV).indexOf(x))), 186);
        }
        // a full-width slider card that drags anywhere (relative); auto = knob drawn hollow (showing the live value, not a setting)
        void slCard(android.graphics.Canvas c, float L, float R, float y, int id, String lab, String note, int v, int mx, String val, boolean auto) { slCard(c, L, R, y, id, lab, note, v, mx, val, auto, 0, null, false, 184); }
        void slCard(android.graphics.Canvas c, float L, float R, float y, int id, String lab, String note, int v, int mx, String val, boolean auto, int pillId, String pill, boolean pillOn) { slCard(c, L, R, y, id, lab, note, v, mx, val, auto, pillId, pill, pillOn, 184); }
        // a full-width slider card that drags anywhere (relative); auto = knob drawn grey (a live value, not a setting).
        // pill: an optional toggle at the top right (Automatic / Off), registered before the card so it wins the tap
        void slCard(android.graphics.Canvas c, float L, float R, float y, int id, String lab, String note, int v, int mx, String val, boolean auto, int pillId, String pill, boolean pillOn, float hh) {
            float x = L + 30 * s, w = R - L - 60 * s, ty0 = y + (hh - 52) * s; slL = x; slW = w;
            float f = v < 0 || mx <= 0 ? 0 : Math.min(1, v / (float) mx); boolean act = drag == id;
            rr(c, L, y, R, y + hh * s, 24, act ? 0xFF1C1C1C : TRACK, 0);
            float pr = R - 30 * s;
            if (pill != null) { float pw = tw(pill, 22, R7) + 48 * s, pl = pr - pw, pt = y + 18 * s, pb = y + 72 * s; boolean down = pressed == pillId;
                rr(c, pl, pt, pr, pb, 27, pillOn ? (down ? 0xFFBDBDBD : WHITE) : down ? 0xFF1A1A1A : 0xFF0B0B0B, pillOn ? 0 : 0xFF5A5A5A);
                tx(c, pill, pl + 24 * s, (pt + pb) / 2 + 8 * s, 22, pillOn ? 0xFF000000 : WHITE, R7); reg(pl - 8 * s, y, pr + 30 * s, pb + 8 * s, pillId); pr = pl - 18 * s; }
            tx(c, lab, L + 30 * s, y + 52 * s, 28, WHITE, R7); float vw = tw(val, 28, MONOB);
            if (note != null && !note.isEmpty()) tx(c, fit(note, 18, R4, pr - vw - 30 * s - (L + 30 * s + tw(lab + "  ", 28, R7))), L + 30 * s + tw(lab + "  ", 28, R7), y + 52 * s, 18, DIM, R4);
            txR(c, val, pr, y + 54 * s, 28, WHITE, MONOB);
            rr(c, x, ty0 - 9 * s, x + w, ty0 + 9 * s, 9, 0xFF262626, 0);
            if (f > 0) rr(c, x, ty0 - 9 * s, x + Math.max(18 * s, f * w), ty0 + 9 * s, 9, auto ? 0xFF7A7A7A : WHITE, 0);
            p.setColor(auto ? 0xFF7A7A7A : WHITE); c.drawCircle(x + f * w, ty0, (act ? 34 : 28) * s, p); p.setColor(0xFF000000); c.drawCircle(x + f * w, ty0, (act ? 10 : 8) * s, p);
            reg(L, y, R, y + hh * s, id); // the whole card drags
        }
        // green up to limit-20 (60), fading to orange at limit-10 (70), to red at limit-2 (78: clocks trimmed, 80 = ceiling)
        int heat(long t) { int lim = ci("temp_limit", 80); return grad(t, lim - 20, lim - 10, lim - 2); }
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
        static String hzWord() { return "cap".equals(hzMode) ? " (FPS cap)" : "set".equals(hzMode) ? " (your setting)" : "auto".equals(hzMode) ? " (auto)" : "forced".equals(hzMode) ? " (Thor Tuner list)" : sPkg != null ? " (system)" : ""; }
        static String padName(int m) { return m == 0 ? "PS5 buttons" : m == 1 ? "Nintendo buttons" : m == 2 ? "Buttons off" : ""; }
        float row(android.graphics.Canvas c, String k, String v, float l, float r, float y, int vc) { tx(c, k, l, y, 17, DIM, R4); return txR(c, v, r, y, 19, vc, MONOB); }
        // a horizontal meter: track, optional cap tick (green), fill
        void bar(android.graphics.Canvas c, float l, float r, float y, float fill, float cap, int col) {
            float h = 10 * s; p.setColor(0xFF1E1E1E); c.drawRoundRect(l, y, r, y + h, h / 2, h / 2, p);
            if (cap >= 0) { p.setColor(0xFF3A3A3A); c.drawRoundRect(l, y, l + (r - l) * cap, y + h, h / 2, h / 2, p); }
            if (fill > 0.005f) { p.setColor(col); c.drawRoundRect(l, y, l + Math.max(h, (r - l) * Math.min(1, fill)), y + h, h / 2, h / 2, p); }
            if (cap >= 0) { p.setColor(OK); float cx = Math.min(r - 1.5f * s, l + (r - l) * cap); c.drawRect(cx - 1.5f * s, y - 4 * s, cx + 1.5f * s, y + h + 4 * s, p); } // the tick is always shown, also at the top clock
        }
        void titleR(android.graphics.Canvas c, float r, float t, String v, int col) { txR(c, v, r - 18 * s, t + 33 * s, 19, col, MONOB); }
        float kv(android.graphics.Canvas c, float x, float y, String k, String v, int col) { x += tx(c, k + " ", x, y, 21, DIM, R4); return x + tx(c, v, x, y, 23, col, MONOB) + 26 * s; }
        void monitor(android.graphics.Canvas c, float L, float R, long ms) {
            int lim = ci("temp_limit", 80); long tt = Math.max(cpuT, gpuT); boolean hot = tt >= lim - 2, run = sPkg != null;
            // status line: state, refresh rate, button layout, what is making room for the game
            float x = L, y = 96 * s;
            if (hot) { warn(c, x + 14 * s, y - 9 * s, 28 * s); x += 36 * s; x += tx(c, "Too hot, " + (tt >= lim ? "clocks cut" : "cooling down"), x, y, 22, HOT, R6); }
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
            if (have) for (int i = 0; i < k; i++) { int j = f.length - k + i; double v = (f[j] - f[j - 1]) / 1e6; fv[i] = v; fs2[i] = v; sum += v; mx = Math.max(mx, v); if (v > bad) hitch++; }
            if (have && la != null) for (int i = Math.max(0, la.length - k); i < la.length; i++) { double v = la[i] / 1e6; if (v > 0 && v < 500) lv[ln++] = v; }
            double p99 = 0, lat = 0;
            if (have) { Arrays.sort(fs2, 0, k); p99 = fs2[(int) Math.floor(0.99 * (k - 1))]; if (ln > 0) { Arrays.sort(lv, 0, ln); lat = lv[ln / 2]; } }
            float bx = 18 * s, by = tT + 122 * s, r1 = tT + 172 * s, r2 = tT + 206 * s;
            card(c, a1, tT, a1 + w3, tB, "FPS");
            if (have && elGen > 1 && sPkg.equals(elPkg)) txR(c, "game " + Math.round((double) fps / elGen) + " fps, x" + elGen + " frame gen", a1 + w3 - 18 * s, tT + 33 * s, 17, DIM, R4);
            if (have) {
                float w = tx(c, String.valueOf(fps), a1 + bx, by, 80, fps >= target - 3 ? OK : HOT, MONOB); tx(c, "/ " + target, a1 + bx + w + 12 * s, by, 28, DIM, R4);
                kv(c, a1 + bx, r1, "1% low", Math.round(Math.min(target, 1000 / p99)) + " fps", 1000 / p99 >= target * 0.9 ? WHITE : HOT);
                kv(c, a1 + bx, r2, "Latency", ln > 0 ? String.format("%.0f ms", lat) : "-", WHITE);
            } else { tx(c, "-", a1 + bx, by, 80, MUTE, MONOB); tx(c, run ? "waiting for frames" : "no game running", a1 + bx, r1, 21, MUTE, R4); }
            ring(c, -10, a1 + w3 - 62 * s, tT + 118 * s, 38 * s, have ? fps / (float) Math.max(1, target) : 0, have && fps >= target - 3 ? ACC : HOT);
            card(c, a2, tT, a2 + w3, tB, "TEMPERATURE");
            if (hot) warn(c, a2 + w3 - 34 * s, tT + 28 * s, 30 * s);
            { float w = tx(c, String.valueOf(tt), a2 + bx, by, 80, heat(tt), MONOB); tx(c, "\u00b0C", a2 + bx + w + 6 * s, by, 28, heat(tt), MONOB);
              if (!hot) txR(c, "limit " + lim + "\u00b0C", a2 + w3 - 18 * s, tT + 33 * s, 18, MUTE, R4);
              ring(c, -12, a2 + w3 - 62 * s, tT + 118 * s, 38 * s, (tt - 30f) / Math.max(1, lim - 30), heat(tt)); // temperature from 30 C to the limit
              float xx = kv(c, a2 + bx, r1, "CPU", cpuT + "\u00b0", heat(cpuT)); kv(c, xx, r1, "GPU", gpuT + "\u00b0", heat(gpuT));
              long fr = rpm(); xx = kv(c, a2 + bx, r2, "Battery", btemp + "\u00b0", grad(btemp, 36, 41, 45)); kv(c, xx, r2, "Fan", fr < 0 ? "Odin" : fr == 0 ? "off" : (fr + 50) / 100 / 10.0 + "k", WHITE); }
            card(c, a3, tT, R, tB, "RAM");
            { int rc = grad(ramUse, 50, 70, 88); String[] rp = ram.split("/"); String used = rp[0], tot = rp.length > 1 ? "/ " + rp[1] : "";
              float rs = Math.min(80, 80 * (R - 132 * s - a3 - bx - 12 * s - tw(tot, 28, R4)) / Math.max(1, tw(used, 80, MONOB))); // "10.4 / 16 GB" ran into the ring
              float w = tx(c, used, a3 + bx, by, rs, rc, MONOB); tx(c, tot, a3 + bx + w + 12 * s, by, 28, DIM, R4);
              txR(c, Math.round(ramUse) + "% used", R - 18 * s, tT + 33 * s, 18, rc, R6); ring(c, -11, R - 62 * s, tT + 118 * s, 38 * s, (float) ramUse / 100, rc);
              kv(c, a3 + bx, r1, "Game", run && gameRss > 0 ? String.format("%.1f GB", gameRss / 1048576.0) : "-", WHITE);
              kv(c, a3 + bx, r2, "Memory bus", ddr, WHITE); }

            // FRAME TIME graph, full width: dashed = the target, red = late frames
            float pt = 354 * s, pb = 494 * s; card(c, L, pt, R, pb, "FRAME TIME");
            if (have) { float w = txR(c, hitch + " late", R - 18 * s, pt + 33 * s, 19, hitch > 0 ? HOT : OK, R6);
                txR(c, String.format("avg %.1f ms   worst %.1f ms   ", sum / k, mx), R - 18 * s - w, pt + 33 * s, 19, DIM, R4); }
            else txR(c, "no game rendering", R - 18 * s, pt + 33 * s, 19, MUTE, R4);
            float gl = L + 18 * s, gr = R - 110 * s, gT = pt + 48 * s, gB = pb - 14 * s; double hi = tgt * 2.5;
            p.setColor(0xFF1E1E1E); c.drawRect(gl, gB, gr, gB + 2 * s, p);
            float y2 = gB - (float) (tgt * 2 / hi) * (gB - gT); p.setColor(0xFF161616); c.drawRect(gl, y2, gr, y2 + 1.5f * s, p);
            tx(c, String.format("%.0f ms", tgt * 2), gr + 14 * s, y2 + 7 * s, 18, MUTE, MONO);
            float y1 = gB - (float) (tgt / hi) * (gB - gT);
            for (float dx = gl; dx < gr; dx += 16 * s) { p.setColor(0xFF6E6E6E); c.drawRect(dx, y1, Math.min(gr, dx + 8 * s), y1 + 2 * s, p); }
            tx(c, String.format("%.1f", tgt), gr + 14 * s, y1 + 7 * s, 18, DIM, MONO);
            if (have) {
                float step = (gr - gl) / 126;
                path.reset();
                for (int i = 0; i < k; i++) { float px = gr - (k - 1 - i) * step, py = gB - (float) (Math.min(fv[i], hi) / hi) * (gB - gT); if (i == 0) path.moveTo(px, py); else path.lineTo(px, py); }
                st.setColor(WHITE); st.setStrokeWidth(3 * s); st.setStrokeJoin(android.graphics.Paint.Join.ROUND); c.drawPath(path, st);
                for (int i = 0; i < k; i++) if (fv[i] > bad) { float px = gr - (k - 1 - i) * step, py = gB - (float) (Math.min(fv[i], hi) / hi) * (gB - gT); p.setColor(HOT); c.drawCircle(px, py, 6 * s, p); }
            }

            // CLOCKS: the four domains side by side, then what the governor did last
            float ct = 506 * s, cb = 700 * s; card(c, L, ct, R, cb, "CLOCKS");
            String[] lbl = {"Little CPU", "Mid CPU", "Big CPU", "GPU"}; float cw = (R - L - 36 * s) / 4;
            for (int i = 0; i < 4 && i < doms.size(); i++) {
                Dom d = doms.get(i); float top = d.f[d.top] / (d.gpu ? 1e6f : 1e3f), l = L + 18 * s + i * cw, r = l + cw - 30 * s;
                barA[i] = Math.min(1, cur[i] / top); capA[i] = Math.min(1, capK[i] / top);
                tx(c, lbl[i], l, ct + 66 * s, 20, DIM, R6);
                if (d.parkEff() > 0) txR(c, d.parkEff() + " core" + (d.parkEff() > 1 ? "s" : "") + " off", r, ct + 66 * s, 18, ORANGE, R6);
                float w = tx(c, String.valueOf(cur[i]), l, ct + 112 * s, 38, WHITE, MONOB); tx(c, "MHz", l + w + 8 * s, ct + 112 * s, 17, MUTE, R4);
                bar(c, l, r, ct + 128 * s, barA[i], capA[i], WHITE);
                tx(c, Math.round(d.util * 100) + "% load", l, ct + 172 * s, 19, d.util >= 0.85 ? WHITE : DIM, R4);
                txR(c, "max " + capK[i] + (!d.gpu && i == 2 && capK[i] > d.mhz() ? " (= mid)" : ""), r, ct + 172 * s, 19, OK, MONO); // big's limit follows the mid clock in a game (applyCaps): say so, the tick is higher than its own cap on purpose // the green tick's value: the clock limit now
            }
            // WHAT IT'S DOING: the last 3 actions in plain words, newest on top and brightest, coloured badge per kind
            float at = 714 * s, ab = 862 * s; card(c, L, at, R, ab, "WHAT IT'S DOING");
            if (actN == 0) tx(c, fit(learning(), 24, R6, R - L - 36 * s), L + 18 * s, at + 80 * s, 24, DIM, R6);
            for (int n = 0; n < 3 && n < actN; n++) {
                int j = Math.floorMod(actN - 1 - n, actMsg.length); float ly = at + 68 * s + n * 33 * s;
                boolean fresh = n == 0 && ms - actAt < 10000; int col = kindCol(actKind[j]);
                badge(c, L + 32 * s, ly - 9 * s, n == 0 ? 13 * s : 10 * s, actKind[j], n == 0 ? col : (col & 0x00FFFFFF) | 0x88000000);
                float tw0 = txR(c, actTime[j], R - 18 * s, ly, 18, MUTE, MONO);
                tx(c, fit(actMsg[j], n == 0 ? 25 : 21, n == 0 ? R6 : R4, R - L - 90 * s - tw0), L + 56 * s, ly, n == 0 ? 25 : 21, fresh ? WHITE : n == 0 ? 0xFFD0D0D0 : DIM, n == 0 ? R6 : R4);
            }
        }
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
            float L = 36 * s, R = getWidth() - 36 * s, mid = getWidth() / 2f, split = L + 668 * s; long ms = System.currentTimeMillis();
            c.drawColor(0xFF000000);
            float rise = Math.max(0, 1 - (ms - openAt) / 450f); rise = rise * rise * rise; c.save(); c.translate(0, rise * 48 * s);
            // header: the game on the left, battery / power / time on the right
            String pkg = sPkg != null ? sPkg : vis[0]; boolean game = pkg != null && !isHome(pkg);
            float x = chip(c, R, 50 * s, "", String.format("%tR", new Date()), WHITE, 22);
            x = chip(c, x - 10 * s, 50 * s, "", watt, WHITE, 22);
            x = chip(c, x - 10 * s, 50 * s, "Battery", batt, WHITE, 22);
            if (replayWanted()) x = chip(c, x - 10 * s, 50 * s, "", ((ms / 1000) % 2 == 0 ? "\u25CF" : "\u25CB") + " Live", HOT, 22); // instant replay recording (blinks with the 1 s redraw)
            tx(c, fit(game ? gameTitle(pkg) : "No game open", 36, R7, x - L - 24 * s), L, 54 * s, 36, WHITE, R7);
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
                float gw = 400 * s, tw1 = (R - L - gw - 3 * 10 * s) / 3; seg(c, L, sT, L + gw, sB, sy, "Game settings", false, 2);
                boolean rpOn = "on".equals(user.getProperty("replay", "off"));
                String[] tl = {wantPause != paused || pauseBusy ? (wantPause ? "Pausing" : "Resuming") : paused ? "Resume" : "Pause", "Screenshot", rpOn ? "Save clip" : "Replay off"};
                for (int i = 0; i < 3; i++) { float l = L + gw + 10 * s + i * (tw1 + 10 * s), r = l + tw1; int id = 4 + i; boolean en = game && (i != 0 || sPkg != null), lit = i == 0 && paused, down = pressed == id;
                    rr(c, l, sT, r, sB, 14, lit ? ACC : down ? 0xFF1A1A1A : 0xFF0D0D0D, lit ? 0 : en ? 0xFF262626 : 0xFF1A1A1A);
                    int col = lit ? INK : !en ? MUTE : i == 2 && rpOn ? ORANGE : WHITE; float iw = 24 * s;
                    String t = fit(tl[i], 22, R7, tw1 - iw - 24 * s); float x0 = (l + r) / 2 - (iw + 10 * s + tw(t, 22, R7)) / 2, icy = sy - 8 * s;
                    tool(c, i == 0 ? (paused ? 'r' : 'p') : i == 1 ? 'c' : 'o', x0 + iw / 2, icy, iw, col, i == 2 && rpOn && en);
                    tx(c, t, x0 + iw + 10 * s, sy, 22, col, R7);
                    if (en) reg(l, sT, r, sB, id); }
            }
            float bt = 960 * s, bb = getHeight() - 30 * s, cy = (bt + bb) / 2 + 11 * s;
            if (tab == 1) { // Restart applies the game settings
                String rl2 = game ? fit("Restart " + appName(pkg), 30, R7, mid - L - 60 * s) : "No game";
                rr(c, L, bt, mid - 8 * s, bb, 16, pressed == 3 ? 0xFF1A1A1A : CARD, game ? WHITE : LINE);
                tx(c, rl2, (L + mid - 8 * s) / 2 - tw(rl2, 30, R7) / 2, cy, 30, game ? WARM : MUTE, R7); reg(L, bt, mid - 8 * s, bb, 3);
            } else {
                String cl = game ? fit("Close " + appName(pkg), 30, R7, mid - L - 60 * s) : "No game";
                rr(c, L, bt, mid - 8 * s, bb, 16, pressed == 0 ? 0xFF2A0C0C : CARD, game ? HOT : LINE);
                tx(c, cl, (L + mid - 8 * s) / 2 - tw(cl, 30, R7) / 2, cy, 30, game ? HOT : MUTE, R7); reg(L, bt, mid - 8 * s, bb, 0);
            }
            rr(c, mid + 8 * s, bt, R, bb, 16, ACC, 0); reg(mid + 8 * s, bt, R, bb, 1);
            tx(c, "Hide", (mid + 8 * s + R) / 2 - tw("Hide", 30, R7) / 2, cy, 30, INK, R7);
            String ts = toast; long ta = System.currentTimeMillis() - toastAt;
            if (ts != null && ta < 3000) { // confirmation banner over the page, just above the buttons: pops up (slight overshoot), fades out
                if (ta < 260 || ta > 2740) animUntil = ms + 40;
                float in = Math.min(1, ta / 260f) - 1, sc = 1 + in * in * (2.4f * in + 1.4f), out = Math.min(1, (3000 - ta) / 260f);
                String t = fit(ts, 24, R6, R - L - 80 * s); float w = tw(t, 24, R6) + 64 * s, l = (L + R) / 2 - w / 2, t0 = 792 * s, b0 = 856 * s;
                c.saveLayerAlpha(l - 20 * s, t0 - 20 * s, l + w + 20 * s, b0 + 20 * s, (int) (255 * Math.min(1, Math.max(0, out)))); c.scale(sc, sc, (L + R) / 2, (t0 + b0) / 2);
                rr(c, l, t0, l + w, b0, 32, WHITE, 0); tx(c, t, l + 32 * s, (t0 + b0) / 2 + 8 * s, 24, 0xFF000000, R6); c.restore();
            }
            c.restore();
        }
    }

    // ---------------- main loop
    static volatile long lastTick;
    static String[] vis = new String[2];
    static void tick() {
        long ms = System.currentTimeMillis(), now = System.nanoTime();
        applyHz(ms);
        if (ticks++ % 4 == 0) { loadCfg(); loadLists(); memTune(); }
        String[] rc = reqCfg; if (rc != null) { reqCfg = null; userSet(rc[0], rc[1], rc[2]); }
        String rs = reqRestart; if (rs != null) { reqRestart = null; restartGame(rs); }
        for (String[] q; (q = reqQ.poll()) != null; ) try { gset(q[0], q[1], q[2]); } catch (Throwable t) { log("setting " + q[1] + ": " + t); }
        int rqh = reqHz; if (rqh != 0) { reqHz = 0; userHz(rqh); } // after reqQ (fps cap cleared first); not in control(): paused for Game settings = control() skipped, 60/120 taps never applied
        if (reqShot) { reqShot = false; new Thread(ThorGov::screenshot, "shot").start(); }
        int rfn = reqFan; if (rfn != -3) { reqFan = -3; String k = sPkg != null ? sPkg + ".fan" : "fan", nv = rfn < 0 ? "auto" : String.valueOf(rfn);
            if (!nv.equals(user.getProperty(k))) { boolean modeCh = (rfn < 0) != (fanMan() < 0); user.setProperty(k, nv); save(user, D + "/gov_user.prop");
                if (modeCh) { log((sPkg != null ? sPkg : "all") + " fan " + (rfn < 0 ? "automatic" : "manual")); note(rfn < 0 ? "Fan: Automatic" + (sPkg != null ? " (saved for this game)" : "") : "Fan: manual" + (sPkg != null ? " (saved for this game)" : "")); } } }
        int[] rq = {reqBri, reqVol, reqSat}; reqBri = reqVol = reqSat = -1;
        for (int i = 0; i < 3; i++) if (rq[i] >= 0) try { slApply(i, rq[i]); slKeep(i, rq[i]); } catch (Throwable t) { log(SLK[i] + " slider: " + t); }
        int rbt = reqBot; if (rbt > 0) { reqBot = -1; user.setProperty(bkey("bbri"), String.valueOf(rbt)); save(user, D + "/gov_user.prop"); dimPanel(1, BL1); } // bottom slider: applied now, not on the next heat pass
        String[] rf = reqFlt; if (rf != null) { reqFlt = null; user.setProperty(rf[0] + ".flt", rf[1]); save(user, D + "/gov_user.prop"); log(rf[0] + " filter " + rf[1]); osd(appName(rf[0]) + ": " + FL[Arrays.asList(FN).indexOf(rf[1])] + " filter (saved for this game)"); if (rf[0].equals(sPkg)) fltSet(rf[1]); }
        if (ticks % 20 == 11 && colourSet) fltColour(colourNow()); // Android's colour settings (night light) rewrite the same matrix
        String[] rh = reqHdr; if (rh != null) { reqHdr = null; user.setProperty(rh[0] + ".hdr", rh[1]); save(user, D + "/gov_user.prop"); log(rh[0] + " hdr " + rh[1]); osd(appName(rh[0]) + ": Adaptive HDR " + HDRL[Arrays.asList(HDRN).indexOf(rh[1])] + " (saved for this game)"); if (rh[0].equals(sPkg)) hdrOn = rh[1]; }
        fltSync(); // Android's colour settings (night light) rewrite the same matrix
        if (ticks % 20 == 7 && ci("bottom_keys", 1) == 1) keysGuard(); // ~5 s in a game, ~20 s idle
        if (sPkg != null && !sPkg.equals(apiFor) && ms - sStart > 15000 && ticks % 4 == 2) {
            String a = detectApi(sPkg); apiFor = sPkg;
            if (a != null && !a.equals(learn.getProperty(sPkg + ".api")) && !("Vulkan".equals(a) && "OpenGL ES".equals(learn.getProperty(sPkg + ".api")) && viaAngle(sPkg))) { learn.setProperty(sPkg + ".api", a); save(learn, D + "/gov_learn.prop"); log(sPkg + " renders with " + a); } // ANGLE's Vulkan isn't the game's own API
        }
        if (sPkg != null && fgFinalAt != sStart && ticks % 8 == 5) { fgNote(sPkg); String v = fgAt.get(sPkg); if (v != null && v.endsWith(":1")) fgFinalAt = sStart; }
        if (sPkg != null && ms - sStart > 8000 && ticks % 20 == 11 && peakFps() >= 10) new File("/data/data/" + sPkg + "/cache/angle_try").delete(); // drew frames on ANGLE = fine (thorfg crash guard; quitting early isn't a failure)
        if (sPkg != null && ms - sStart > 30000 && ticks % 120 == 9) { int pf = peakFps();
            if (!sKey.contains("#fg") && pf >= 10) { learn.setProperty(sKey + ".basefps", String.valueOf(pf)); learn.setProperty(sPkg + ".basefps", String.valueOf(pf)); } // the game's normal fps: frame gen's base before it ever runs
            else if (sKey.contains("#fg") && fgAuto(sKey) && pf > 0) { int m = (int) num(fgRun(sPkg), 1), want = fgHzFor(baseFrom(pf, m, curHz, learnedBase(sPkg)), m);
                if (String.valueOf(want).equals(hzPref(sKey)) || want < num(hzPref(sKey), 0) && learnedBase(sPkg) == 0) { } else { userHz(want); learn.setProperty(sKey + ".fghz", "1"); save(learn, D + "/gov_learn.prop"); log(sKey + " frame generation " + m + "x makes " + pf + " fps: " + want + " Hz to match"); } } // normal fps unknown: never lower (output / n under-reads)
        }
        int limit = Math.max(60, Math.min(85, ci("temp_limit", 85))); // never above 85 C (user 2026-12-11)
        if (sPkg == null || ticks % 4 == 1 || temp >= limit - 6) { // 12 sensors: once a second, every tick only near the limit (profiled: 13% of the loop)
            cpuT = maxT(cpuZ); gpuT = maxT(gpuZ); int raw = Math.max(cpuT, gpuT);
            temp = prevRaw < 0 ? raw : Math.min(raw, prevRaw); prevRaw = raw; // must hold for two samples before it counts
        }
        boolean slow = sPkg == null || ticks % 4 == 1; // in a session only frames and control run every 250 ms
        boolean screen = slow ? interactive() : lastScreen; lastScreen = screen;
        boolean govOn = on("gov");
        boolean sys = govOn && sysClocks() && !standby && !sysHot; // standby: we take the clocks even from Odin High. DroidDeck/Eden: Odin High mode runs the clocks, no caps/parking/floors from us
        if (govOn && !sys && !clocksOwned) takeClocks();
        if (sys && !odinHigh) releaseClocks("2"); // 2 = Odin "High Performance" (1 is "Performance")
        if (!govOn && (clocksOwned || odinHigh)) releaseClocks();
        sampleUtil();
        fan(ms, screen, limit); scrOn = screen;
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
            if (slow) { vis = visibleTop(); pad(vis[0]); if (kbObs == null) kbWatch(); standbyTick(ms, true); }
            if (ms - odinAt > 5000) { odinAt = ms; odinDashSync(); } // follows the ayn_dash setting
            if (slow && (new File("/dev/tt_trim").delete() || sPkg == null && !dashOn && !standby && ms - trimAt > 300000)) trimMem(true); // `touch /dev/tt_trim` = trim now (logs PSS)
            if (slow && sPkg != null) { String tf = read("/dev/tt_flt"); if (tf != null && new File("/dev/tt_flt").delete()) reqFlt = new String[]{sPkg, tf.trim()}; } // `echo crt > /dev/tt_flt` = set this game's filter (tests)
            if (slow && new File("/dev/tt_banner").exists()) { String[] g = String.valueOf(read("/dev/tt_banner")).trim().split("\\|"); new File("/dev/tt_banner").delete(); banner(g[0], g.length > 1 ? g[1] : "", g.length > 2 ? (int) num(g[2], 0) : 0); } // `echo "Title|text|0-2" > /dev/tt_banner` = show a banner (tests, scripts)
            if (slow && new File("/dev/tt_shot").delete()) new Thread(ThorGov::screenshot, "shot").start(); // `touch /dev/tt_shot` = Screenshot (tests)
            if (slow && new File("/dev/tt_gset").exists()) { String[] g = String.valueOf(read("/dev/tt_gset")).trim().split("\\s+"); new File("/dev/tt_gset").delete(); if (g.length == 3) reqQ.add(g); } // `echo "pkg key value" > /dev/tt_gset` = a Thor Manager setting tap (tests, scripts)
            if (slow && new File("/dev/tt_pause").delete()) requestPause(!wantPause, "tt_pause"); // `touch /dev/tt_pause` = Pause/Resume (mappable)
            if (slow && new File("/dev/tt_dashtab").exists()) { String v = String.valueOf(read("/dev/tt_dashtab")).trim(); new File("/dev/tt_dashtab").delete(); Dash d = dash; // `echo "1 3" > /dev/tt_dashtab` = Thor Manager page (tab, sub): screenshots/tests (injected taps don't reach it)
                if (d != null) { String[] a = v.split(" "); d.tab = (int) num(a[0], 0); if (a.length > 1) d.sub = (int) num(a[1], 0); d.kick(); } }
            if (slow && new File("/dev/tt_dash").delete()) new Thread(() -> toggleDash(null)).start(); // `touch /dev/tt_dash` = the AYN button's Thor Manager toggle
            String top = vis[0], bot = vis[1];
            if (govOn) boostTick(ms, top, limit);
            if (sPkg != null && !(sPkg.equals(top) || sPkg.equals(bot))) endSession("left");
            if (slow) lookTick(top, bot, true);
            if (slow) { warnTick(ms, limit); if (top != null && !top.equals(banTop)) { boolean first = banTop == null; banTop = top; if (!first && sPkg == null && !isHome(top) && !hands.contains(top) && ms - bootAt > 180000 && gameLike(top) && !top.equals(appliedPkg)) loadBanner(top); else if (isHome(top)) appliedPkg = null; } }
            if (slow && sPkg != null && sPkg.equals(top) && !wantPause && !sKey.equals(keyOf(sPkg))) endSession("game changed"); // not while paused: ending resumed the game under Game settings // another game in the same emulator
            if (sPkg == null) {
                if (govOn) for (Dom d : doms) { int c = standby && ms >= sbReadyAt ? 0 : d.top, k = standby && ms >= sbReadyAt ? d.maxPark : 0; if (d.cap != c || d.park != k) { d.cap = c; d.park = k; markDirty(); } } // standby: lowest clocks
                Set<String> cand = new HashSet<>();
                if (!isHome(top) && !hands.contains(top) && gameLike(top)) cand.add(top);
                if (!isHome(bot) && !hands.contains(bot) && gameLike(bot)) cand.add(bot);
                String best = null; int bf = -1;
                if (!cand.isEmpty()) for (String l : layersOf(cand)) { int f = window(presents(l), now, 60)[0]; if (f > bf) { bf = f; best = l; } }
                if (best != null && (bf >= 20 || held(keyOf(pkgOf(best)), pkgOf(best)))) { if (++lowFpsTicks >= 3) { lowFpsTicks = 0; startSession(pkgOf(best), best); } }
                else lowFpsTicks = 0;
                boolean launching = top != null && !isHome(top) && !hands.contains(top) && gameLike(top); // a game opening: its Hz (and Thor Manager's "your setting") right away, not after the session starts
                if (launching) { String hm = hzSrc(keyOf(top), top); hzMode = "default".equals(hm) ? "auto" : hm; } else hzMode = "base";
                if (sPkg == null && on("gov_hz") && curHz != idleHz(top) && hzRestoreAt == 0) hzRestoreAt = ms + (launching ? 0 : 2000);
                if (hzRestoreAt > 0 && ms >= hzRestoreAt) { if (sPkg == null) setHz(idleHz(top)); hzRestoreAt = 0; }
            } else {
                hzRestoreAt = 0;
                if (standby && govOn && ms >= sbReadyAt) standbyCaps(); else if (!standby) { if (sbCaps != null) standbyRestore(); if (boosting() && govOn && !sysClocks()) boostCaps(); else if (!paused) control(now); } // paused: clocks stay put; loading: full CPU clocks
                if (sampledAt != now) sample(now);
                if (fps < 5 && slow) { String bl = null; int bf2 = 19; for (String l : layersOf(Collections.singleton(sPkg))) { int f = window(presents(l), now, 60)[0]; if (f > bf2) { bf2 = f; bl = l; } } if (bl != null && !bl.equals(sLayer)) { log(sPkg + " frames now in " + bl); sLayer = bl; } } // e.g. menu -> game layer
                if (fps < 5) { if (held(sKey, sPkg) || paused || standby) lowFpsTicks = 0; else if (++lowFpsTicks >= 16) { lowFpsTicks = 0; endSession("stopped rendering"); } } else lowFpsTicks = 0;
            }
            if (slow) bottom(top, bot, true, ms);
            if (slow) { dimGuard(); bgAudioGuard(ms); }
            if (sPkg != null && on("game_prio") && !"0".equals(user.getProperty(sPkg + ".mem"))) prio(true, ms); else if (!demoted.isEmpty()) prio(false, ms);
        }
        thermalGuard(ms, limit); topDim(ms, screen, limit);
        { double pw = powerNow(); tdpStep(ms, pw); if (sPkg != null && pw > 0 && !paused) { sessWh += pw * 0.25 / 3600; sessDis += 0.25; } }
        if (ticks % 4 == 3) { xhairSync(); gyroSync(); }
        if (ms - dndAt > 300000) { dndAt = ms; new Thread(ThorGov::dndOn, "dnd").start(); }
        if (clocksOwned) applyCaps(false);
        if (slow) status(screen);
    }
    static long hzRestoreAt; static volatile boolean lastScreen = true;
    // ---------------- sleep saver: what the Automate "Standby Battery Saver" flow and SleepManager did, 5 s after screen off.
    // Only what we switched off is switched back on (kept in gov.state, so a daemon restart mid-sleep still restores).
    static long offSince; static boolean slept;
    static void sleepEnter() {
        trimMem(false);
        StringBuilder did = new StringBuilder();
        if (!"0".equals(getGlob("wifi_on"))) { sh("cmd wifi set-wifi-enabled disabled"); did.append("wifi "); }
        if ("1".equals(getGlob("bluetooth_on"))) { sh("cmd bluetooth_manager disable"); did.append("bt "); }
        if ("0".equals(getGlob("airplane_mode_on"))) { sh("cmd connectivity airplane-mode enable"); did.append("airplane "); } // after wifi/bt off: leaving airplane restores them off, then we turn them on
        sh("service call sensor_privacy 9 i32 1"); did.append("sensors ");
        String st = String.valueOf(read("/sys/class/power_supply/battery/status")).trim();
        if (!st.equals("Charging") && !st.equals("Full") && "0".equals(getGlob("low_power"))) { sh("cmd power set-mode 1"); did.append("saver "); }
        sh("dumpsys deviceidle force-idle"); did.append("idle");
        // the game on screen when the lid closed: frozen whole (cgroup v2 freezer, what Android does to cached apps), so it
        // uses no CPU and its audio/wakelocks stop keeping the SoC out of suspend; thawed first thing on wake, same pid, same state
        // Before freezing: background-restrict it, so Android holds its jobs/alarms instead of starting a service in a frozen
        // process (no answer in 200 s = ANR = killed). 1.5 s lets services it stops for the restriction finish first.
        if (on("sleep_freeze")) {
            List<String> fz = new ArrayList<>();
            for (String p : vis) { int u = uidOf(p); if (u >= 10000 && !isHome(p) && !fz.contains(p)) fz.add(p); }
            for (String p : fz) { String m = sh("cmd appops get " + p + " RUN_ANY_IN_BACKGROUND");
                if (!m.contains(": ignore")) { sh("cmd appops set " + p + " RUN_ANY_IN_BACKGROUND ignore"); did.append(" rb").append(p).append('=').append(m.contains(": allow") ? "allow" : "default").append(' '); } }
            if (!fz.isEmpty()) try { Thread.sleep(1500); } catch (InterruptedException e) { }
            for (String p : fz) { int u = uidOf(p); if (did.indexOf(" fz" + u + " ") < 0 && write(CG + u + "/cgroup.freeze", 1)) did.append(" fz").append(u).append(' '); }
        }
        state.setProperty("slept", did.toString()); save(state, D + "/gov.state"); slept = true;
        log("sleep: off " + did);
    }
    static final String CG = "/sys/fs/cgroup/uid_";
    static int uidOf(String p) { return p == null || !p.matches("[\\w.]+") ? -1 : (int) num(String.valueOf(sh("stat -c %u /data/data/" + p)), -1); } // a fork, once per sleep
    static void thaw(String did) {
        for (String t : did.split(" ")) if (t.startsWith("fz")) write(CG + t.substring(2) + "/cgroup.freeze", 0);
        for (String t : did.split(" ")) if (t.startsWith("rb") && t.indexOf('=') > 2) sh("cmd appops set " + t.substring(2, t.indexOf('=')) + " RUN_ANY_IN_BACKGROUND " + t.substring(t.indexOf('=') + 1)); // the user's own setting back
    }
    static void sleepExit() {
        slept = false;
        String did = state.getProperty("slept", ""); thaw(did); state.remove("slept"); save(state, D + "/gov.state");
        new Thread(() -> { // radios take a while: never hold the control loop
            if (did.contains("sensors")) sh("service call sensor_privacy 9 i32 0");
            if (did.contains("idle")) sh("dumpsys deviceidle unforce");
            if (did.contains("saver")) sh("cmd power set-mode 0");
            if (did.contains("airplane")) sh("cmd connectivity airplane-mode disable");
            if (did.contains("wifi")) sh("cmd wifi set-wifi-enabled enabled");
            if (did.contains("bt")) sh("cmd bluetooth_manager enable");
            log("wake: back on " + did);
            try { Thread.sleep(3000); } catch (InterruptedException e) { }
            log("wake: panels top " + read(BL0) + " bottom " + read(BL) + (dash != null ? " (Thor Manager)" : "") + (blankFor != null ? " (black for " + blankFor + ")" : "")); // diagnoses a bottom screen that stays off after the lid opens
        }, "wake").start();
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
         .append(",\"target\":").append(sPkg == null ? 0 : target).append(",\"hz\":").append(curHz).append(",\"hzm\":\"").append(hzMode)
         .append("\",\"t\":").append(temp).append(",\"rpm\":").append(rpm)
         .append(",\"duty\":").append(fanOwned ? Math.round(fanDuty * 100 / FAN_MAX) : -1).append(",\"bottom\":\"").append(bottomState).append("\",\"caps\":[");
        for (int i = 0; i < doms.size(); i++) b.append(i > 0 ? "," : "").append(doms.get(i).mhz());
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
         .append(",\"lim\":").append(tLimit).append(",\"jank\":").append(sPkg == null ? 0 : jank)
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
        // mem_tune: MGLRU reclaim (finds cold pages with less CPU, fewer refaults/jank under pressure) and no zram swap
        // read-ahead (page-cluster 0: a swap-in decompresses 1 page, not 2). Off = stock (lru_gen 0x0000, page-cluster 1)
        { String sb = state.getProperty("swap"); if (sb != null) { write(SWAP, sb); state.remove("swap"); save(state, D + "/gov.state"); } } // died mid-game: stock swappiness
        for (String x : state.getProperty("demoted", "").split(",")) { int c = x.indexOf(':'); if (c > 0) demoted.put((int) num(x.substring(0, c), 0), x.substring(c + 1)); }
        if (!demoted.isEmpty()) prio(false, 0); // died mid-game: moved apps back to their groups
        if (state.getProperty("paused") != null) { sh("kill -CONT " + state.getProperty("paused")); log("thawed a game left paused: " + state.getProperty("paused")); state.remove("paused"); save(state, D + "/gov.state"); }
        write(BLK_BG, "no-change");
        if (state.getProperty("pad") != null) { padWrite((int) num(state.getProperty("pad"), 1)); state.remove("pad"); save(state, D + "/gov.state"); } // died mid-game: the user's own button layout back
        write("/dev/cpuctl/background/cpu.shares", 1024); write("/dev/cpuctl/top-app/cpu.uclamp.latency_sensitive", 0); // died mid-game: stock weights (apps it moved go back on their next state change)
        for (String[] k : new String[][]{{"bl0", BL0}, {"blh1", BL1}}) { String b = state.getProperty(k[0]); if (b != null) { write(k[1], num(b, 2047)); state.remove(k[0]); save(state, D + "/gov.state"); } } // died while heat-dimmed
        if (state.remove("flt") != null) { fltColour(null); save(state, D + "/gov.state"); } // died with a filter on: colours back to normal
        if (state.remove("sb_mute") != null) state.setProperty("sb", state.getProperty("sb", "") + " mute"); // old builds' key
        sbPower(false); // died during standby
        { String b = state.getProperty("led"); if (b != null) { putSys(LED, b); state.remove("led"); save(state, D + "/gov.state"); } }
        // stock core_ctl min_cpus, kept across daemon restarts (a restart while parked would read our own lowered value)
        for (Dom d : doms) if (d.cc != null) { String k = "ccmin_" + d.name; if (state.getProperty(k) == null) { state.setProperty(k, String.valueOf(d.ccMin0)); save(state, D + "/gov.state"); } d.ccMin0 = (int) num(state.getProperty(k), d.ccMin0); }
        if (state.getProperty("base_hz") == null) { state.setProperty("base_hz", String.valueOf(readHz())); save(state, D + "/gov.state"); }
        baseHz = Integer.parseInt(state.getProperty("base_hz", "120"));
        curHz = hzSet = readHz();
        slept = state.getProperty("slept") != null; // restored at the next screen on
        loadCfg(); loadLists();
    }

    static void selfTest() {
        long s = 1_000_000_000L; long[] t = new long[61];
        for (int i = 0; i < 61; i++) t[i] = 10 * s + i * 16_666_667L; // 60 fps
        int[] w = window(t, 10 * s + 60 * 16_666_667L, 60);
        if (w[0] < 59 || w[0] > 61 || w[1] != 0) throw new AssertionError("60fps window " + Arrays.toString(w));
        long[] g = new long[]{0, 16_666_667L, 50_000_000L, 66_666_667L};
        if (window(g, 66_666_667L, 60)[1] != 1) throw new AssertionError("jank");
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
          Thread.setDefaultUncaughtExceptionHandler((th, e) -> { try { java.io.StringWriter w = new java.io.StringWriter(); e.printStackTrace(new java.io.PrintWriter(w)); log("CRASH in " + th.getName() + ": " + w); } catch (Throwable t) { } if (prev != null) prev.uncaughtException(th, e); else System.exit(10); }); }
        if (a.length > 0 && a[0].equals("test")) { testing = true; // never write the real gov.log
            selfTest(); init();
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
              if (!snapDown(t) || b.cap != 2) throw new AssertionError("snapDown big " + b.cap); b.cap = 3; b.obsPrev = b.f[1]; b.obsF = 0; good = 40; lastLowerAt = 0; if (snapDown(t)) throw new AssertionError("snapDown within 1 step"); b.cap = b.top; System.out.println("snap ok"); }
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
                if (Dash.grad(60, 60, 70, 78) != Dash.OK || Dash.grad(70, 60, 70, 78) != Dash.ORANGE || Dash.grad(80, 60, 70, 78) != Dash.HOT || Dash.grad(65, 60, 70, 78) == Dash.OK) throw new RuntimeException("grad");
                Properties u0 = user; user = new Properties(); int b0 = baseHz; baseHz = 120;
                if (hzOf("x.test", "x.test") != 120) throw new RuntimeException("hz: unset game must keep the system rate");
                user.setProperty("x.test.hz", "60"); if (hzOf("x.test", "x.test") != 60) throw new RuntimeException("hz: user setting ignored");
                hands.add("x.hands"); int c0 = curHz; curHz = 90; if (idleHz("x.hands") != 90 || !known("x.hands") || !isGame("x.hands")) throw new RuntimeException("hands-off: Hz touched or not a game"); hands.remove("x.hands"); curHz = c0;
                byte[] tb = new byte[16]; tb[0] = 5; tb[1] = 1; tb[8] = (byte) 0x40; tb[9] = (byte) 0x0d; tb[10] = 3; if (le(tb, 0) != 261 || le(tb, 8) != 200000) throw new RuntimeException("event time parse");
                user.setProperty("x.test.hz", "auto"); if (hzOf("x.test", "x.test") != 60 || !"auto".equals(hzSrc("x.test", "x.test"))) throw new RuntimeException("hz: auto");
                { // auto: pinned 60 after a dip -> try 120; 60 content there -> back to 60, longer wait; 110 fps -> stays 120
                  String k0 = sKey; int c1 = curHz; sKey = "x.test"; fpsHist.clear(); autoReset(0); curHz = 60;
                  for (int i = 0; i < 20; i++) fpsHist.add(60); if (autoHz(6000) != 120 || !autoProbe) throw new RuntimeException("auto: no 120 try");
                  curHz = 120; fpsHist.clear(); for (int i = 0; i < 16; i++) fpsHist.add(60); autoAt = 6000; if (autoHz(10000) != 60 || autoWait != 30000 || !"1".equals(learn.getProperty("x.test.t60"))) throw new RuntimeException("auto: 60 content kept 120 / not learned");
                  curHz = 60; autoAt = 10000; autoDip = true; for (int i = 0; i < 20; i++) fpsHist.add(60); if (autoHz(41000) != 0) throw new RuntimeException("auto: 60-only game tried 120 again in a session");
                  autoReset(10000); fpsHist.clear(); for (int i = 0; i < 20; i++) fpsHist.add(60); if (autoHz(16000) != 120) throw new RuntimeException("auto: 60-only game not re-tested next session");
                  learn.remove("x.test.t60"); autoReset(0); autoAt = 10000; autoWait = 30000; autoDip = false; autoProbe = false; if (autoHz(30000) != 0 || autoHz(41000) != 120) throw new RuntimeException("auto: backoff");
                  curHz = 120; fpsHist.clear(); for (int i = 0; i < 16; i++) fpsHist.add(110); autoAt = 41000; if (autoHz(45000) != 0 || autoProbe || !"1".equals(learn.getProperty("x.test.t120"))) throw new RuntimeException("auto: 120 content dropped");
                  learn.remove("x.test.t120"); fpsHist.clear(); for (int i = 0; i < 32; i++) fpsHist.add(30); lastRaisedAt = 0; if (autoHz(60000) != 60) throw new RuntimeException("auto: 30 fps at 120");
                  fpsHist.clear(); for (int i = 0; i < 32; i++) fpsHist.add(68); autoWait = 15000; if (autoHz(70000) != 60 || autoWait != 30000) throw new RuntimeException("auto: struggling at 120");
                  fpsHist.clear(); for (int i = 0; i < 32; i++) fpsHist.add(95); if (autoHz(80000) != 0) throw new RuntimeException("auto: 95 fps dropped");
                  fpsHist.clear(); sKey = k0; curHz = c1; learn.remove("x.test.t60"); learn.remove("x.test.t120"); save(learn, D + "/gov_learn.prop"); } // the probe saved them to disk
                if (!"auto".equals(ug("y.unset", "hz"))) throw new RuntimeException("hz: unset game not shown as Auto");
                user = u0; baseHz = b0; System.out.println("colour/hz/hands/auto ok");
                if (!nintendo("dev.igawa6.edenduo") || !nintendo("org.dolphinemu.dolphinemu") || !nintendo("me.magnum.melonds.nightly") || nintendo("com.activision.callofduty.shooter") || nintendo("org.ppsspp.ppssppduo") || nintendo("app.gamenative") || nintendo("com.epicgames.fortnite")) throw new RuntimeException("pad");
                System.out.println("pad ok");
                { File td = new File("/data/local/tmp/eltest/files/log"); td.mkdirs();
                  write(td + "/x_log.txt", "[ 1] Config <Info> common/settings.cpp:134:LogSettings: MC Renderer.frame_gen: true\n[ 1] Config <Info> common/settings.cpp:134:LogSettings: -C Renderer.frame_gen_multiplier: 2\n[ 2] Core <Info> core/core.cpp:369:Load: Loading Luigi’s Mansion 2 HD (010048701995E000) ...\n");
                  elPkg = null; String g0 = elGame; boolean ok = emuLogAt("/data/local/tmp/eltest/files/log", "eltest");
                  if (!ok || !"Luigi's Mansion 2 HD".equals(elGame) || elGen != 2) throw new RuntimeException("emu log: " + elGame + " x" + elGen);
                  elPkg = null; elGame = g0; elGen = 1; System.out.println("emulog ok"); }
                { String dmp = "    Type     Id Active Client Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB  R dB  VS dB   Server FrmCnt  FrmRdy F Underruns  Flushed   Latency\n"
                    + "            360    yes  27660    7177     351 A  0x009 00000001 00000003  32728  3   1  2   -23     0     0     0  000C76CE   1974       0 A     69818        0   57.22 k\n"
                    + "       S    352     no   2642    6857     343 S  0x600 00000001 00000003  32000  3   e  4   -16     0     0     0  00013362  78690       0 f         0        0   59.18 k\n"
                    + "             55    yes   2642      73      26 P  0x401 00000001 00000003  48000  3   1  2  -inf    -6    -6     0  0544D7C0  24000   24000 A     36486        0  570.13 k\n";
                  int[] sr = {0}; long u = emuUnder(dmp, new HashSet<>(Arrays.asList("27660", "27661")), sr), none = emuUnder(dmp, new HashSet<>(Arrays.asList("999")), new int[1]);
                  if (u != 69818 || sr[0] != 32728 || none != -1) throw new RuntimeException("emu audio " + u + " " + sr[0] + " " + none); { String d = "            405     no  16668    7849     396 A  0x009 00000005 00000003  48000  3   1  2   -14     0     0     0  0054FBC0   4096       0 A     70528        0   55.86 k\n       S    411     no  16668    7897     402 S  0x600 00000001 00000001  44100  3   e  4   -31   -16   -16     0  00003C4B  15435       0 f         0        0   68.36 k\n             56    yes  16668   95993      27 A  0x000 00000005 00000003  48000  3   1  2   -14     0     0     0  00020940   4096    4096 A         0        0  155.30 t";
              Map<String, String> m = audTracks(d, "16668", false); if (!"no A 0054FBC0".equals(m.get("405")) || !"no S 00003C4B".equals(m.get("411")) || !audTracks(d, "16668", true).keySet().equals(new HashSet<>(Arrays.asList("56")))) throw new RuntimeException("audTracks " + m);
              if (!audStuck(new HashSet<>(Arrays.asList("405")), m, m) || audStuck(new HashSet<>(Arrays.asList("411", "56")), m, m)) throw new RuntimeException("audStuck"); }
            if (jifPct(58, 1000) != 58 || jifPct(100, 2000) != 50) throw new RuntimeException("jifPct " + jifPct(58, 1000)); System.out.println("emu audio ok"); }
                { String v0 = vis[0], tg = topGame; vis[0] = "x.emu"; topGame = "Manhunt_2_USA.iso"; String t1 = gameTitle("x.emu"); topGame = "Super Mario Odyssey [0100000000010000][v0].nsp"; String t2 = gameTitle("x.emu");
                  vis[0] = v0; topGame = tg; if (!"Manhunt 2 USA".equals(t1) || !"Super Mario Odyssey".equals(t2)) throw new RuntimeException("title: " + t1 + " | " + t2); System.out.println("title ok"); }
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
                  boolean ok = lo[0] > 1.7 && lo[0] < 1.9 && lo[1] > 0.78 && lo[1] < 0.84 && hi[0] == 1 && hi[1] < 0.55 && hi[1] > 0.48 // headroom made automatically at max brightness
                    && hdrPlan(2000, 2.2)[1] * 2000 > lo[1] * 1000 && hi[1] * 4095 > hdrPlan(3000, 2.2)[1] * 3000 // game white follows the brightness slider all the way
                    && Math.abs(maskA(1, 1, 2.2) - (1 - Math.pow(1 / 2.2, 1 / MG))) < 1e-9 && maskA(2.2, 1, 2.2) == 0 && maskA(1, 1, 1) == 0 // normal areas back to your level, highlights unmasked
                    && hdrGain(1, 3, 1, 0.6) == 3 && hdrGain(0.05, 3, 1, 0.6) == 0.6 && hdrGain(0.5, 3, 1, 0.6) == 1 && hiliteW(0.6) == 0 && hiliteW(0.95) == 1 && hiliteW(0.8) > 0.3 && hiliteW(0.8) < 0.8 && hdrMat(0) == null && Math.abs(hdrMat(0.04)[0] + hdrMat(0.04)[3] - 1) < 1e-6;
                  if (!ok) throw new RuntimeException("hdr"); System.out.println("hdr ok"); }
            }
            if (v[0] != null) System.out.println("uses bottom: " + usesOtherDisplay(v[0]));
            return;
        }
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Constructor<?> c = at.getDeclaredConstructor(); c.setAccessible(true);
        Object thread = c.newInstance();
        Field f = at.getDeclaredField("sCurrentActivityThread"); f.setAccessible(true); f.set(null, thread);
        ctx = at.getMethod("getSystemContext").invoke(thread);
        ui = new Handler(Looper.getMainLooper());
        init();
        log("start: " + capStr() + " baseHz=" + baseHz); wifiLow(false);
        watchHome();
        removeBlankTask(); // a black bottom screen left over from a previous daemon
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (clocksOwned || odinHigh) releaseClocks();
            if (fanOwned || fanSmart) releaseFan();
            if (state.getProperty("pad") != null) padWrite((int) num(state.getProperty("pad"), 1));
            if (curHz != baseHz && on("gov_hz")) setHz(baseHz);
            log("stop");
        }));
        Thread ctl = new Thread(() -> {
            while (true) {
                try { tick(); } catch (Throwable e) { log("tick error: " + e); }
                lastTick = System.nanoTime() / 1000000; // monotonic: stops in deep sleep, as the threads do
                try { Thread.sleep(sPkg != null ? 250 : lastScreen ? 1000 : 2000); } catch (InterruptedException e) { return; }
            }
        }, "ctl");
        ctl.start();
        Thread amb = new Thread(ThorGov::ambientLoop, "ambient"); amb.setDaemon(true); amb.setPriority(Thread.MIN_PRIORITY); amb.start();
        Thread hdr = new Thread(ThorGov::hdrLoop, "hdr"); hdr.setDaemon(true); hdr.setPriority(Thread.MIN_PRIORITY); hdr.start();
        Thread rp = new Thread(ThorGov::replayLoop, "replay"); rp.setDaemon(true); rp.setPriority(Thread.MIN_PRIORITY); rp.start();
        Thread tb = new Thread(ThorGov::turboLoop, "turbo"); tb.setDaemon(true); tb.start();
        // watchdog: a stuck binder dump must not freeze the clocks; tt.sh _gov restarts us
        ui.postDelayed(new Runnable() { public void run() {
            if (lastTick > 0 && System.nanoTime() / 1000000 - lastTick > 30000) { log("watchdog: control loop stuck, exiting"); System.exit(2); }
            ui.postDelayed(this, 5000);
        } }, 5000);
        // an exception in a UI callback (draw, animator) used to kill the whole daemon mid pause (SIGKILL, game left frozen): log it and keep looping
        long[] uiErr = new long[2]; // {window start ms, count}
        for (;;) try { Looper.loop(); } catch (Throwable t) {
            java.io.StringWriter w = new java.io.StringWriter(); t.printStackTrace(new java.io.PrintWriter(w)); log("ui thread error (kept running): " + w);
            long n = System.currentTimeMillis(); if (n - uiErr[0] > 10000) { uiErr[0] = n; uiErr[1] = 0; } if (++uiErr[1] > 5) throw t; } // a loop of errors: let tt.sh restart us
    }
}
