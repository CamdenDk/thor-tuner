// Thor speaker DSP daemon (system uid via app_process; started by magisk module thor_louder_speaker/service.sh).
// Replaces Wayfinder's speaker EQ + "+12 dB" (that pushed +27 dB into a 10:1 limiter = clipping) with:
// Wayfinder's speaker EQ curve -> 3-band compressor (slow on bass so the small speakers aren't overdriven) -> brick-wall limiter.
// Global (session 0) on the primary output; the module's policy overlay routes all speaker audio there. Off on headphones/BT/USB/HDMI.
// Build: build.sh. Self-check: app_process / ThorDsp test
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.DynamicsProcessing;
import android.media.audiofx.DynamicsProcessing.*;
import java.util.Arrays;
import java.util.List;

public class ThorDsp {
    // Gain follows media volume (fixed +21 dB = low volumes too loud; 6..21 dB = bottom and top too quiet).
    // Mid band net level vs a flat path: step 1 about -4 dB, step 7 +17 dB, step 15 +30 dB; the compressors keep it clean.
    // Speaker sound per game (Thor Tuner writes Settings.System thor_dsp_preset): std | bass (+4 dB low end) | voice (mids +3, bass -2)
    // | night (5 dB quieter in, mids compressed harder, bass -3: loud parts tamed, speech kept)
    static volatile String preset = "std";
    static float inputGain(float v) { return 14 + 13 * v - (preset.equals("night") ? 5 : 0); }  // v = media volume 0..1
    // Volume 0 = silence from the speakers, whatever plays: Android mutes only media there, and this effect added its +14 dB to everything else (system and
    // notification sounds, streams with a lowest step above 0). Only an alarm that is ringing still gets through.
    static final float SILENT = -200; static volatile boolean silent;
    static boolean silence(int vol, boolean alarm) { return vol == 0 && !alarm; }
    static boolean alarmOn(AudioManager am) {
        try { for (Object c : (List<?>) am.getClass().getMethod("getActivePlaybackConfigurations").invoke(am)) { Object a = c.getClass().getMethod("getAudioAttributes").invoke(c);
                if ((Integer) a.getClass().getMethod("getUsage").invoke(a) == 4) return true; } } // USAGE_ALARM
        catch (Throwable t) { if (!alarmErr) { alarmErr = true; System.out.println("alarm check: " + t); } return true; } // can't tell: never swallow an alarm
        return false; }
    static boolean alarmErr;
    static float bassPost(float v) { return 3 + 4 * (1 - v) + (preset.equals("bass") ? 4 : preset.equals("voice") ? -2 : preset.equals("night") ? -3 : 0); }
    static MbcBand mid() { boolean n = preset.equals("night"); return new MbcBand(true, 4000, 5, 150, n ? 5f : 3f, n ? -24 : -18, 6, -90, 1, 0, preset.equals("voice") ? 6 : 3); } // loudness compensation: more bass at low volume, where ears lose it first
    // Wayfinder speaker correction curve (Hz, dB), interpolated on log frequency.
    static final float[][] CURVE = {{70,-32},{110,-4.5f},{120,-4},{200,-4},{300,-5},{444,-9},{600,-13.5f},{700,-17},{850,-17},{1200,-18.5f},
        {1860,-20},{2800,-19.5f},{3800,-21.5f},{5000,-13},{7000,-6},{9050,-0.5f},{11000,0.5f},{12000,-0.5f},{16000,-3}};
    // headset, headphones, USB device/headset, HDMI, BT A2DP/SCO, BLE headset/speaker, hearing aid, line, BLE broadcast
    static final List<Integer> EXTERNAL = Arrays.asList(3, 4, 11, 22, 9, 8, 7, 26, 27, 23, 5, 30);

    static float gainAt(float f) {
        if (f <= CURVE[0][0]) return CURVE[0][1];
        for (int i = 1; i < CURVE.length; i++) if (f <= CURVE[i][0]) {
            float[] a = CURVE[i - 1], b = CURVE[i];
            return a[1] + (b[1] - a[1]) * (float) ((Math.log(f) - Math.log(a[0])) / (Math.log(b[0]) - Math.log(a[0])));
        }
        return CURVE[CURVE.length - 1][1];
    }

    static float freqAt(float x) { return (float) Math.exp((Math.log(20000) - Math.log(25)) * x + Math.log(25)); }

    static DynamicsProcessing create() {
        Config cfg = new Config.Builder(0, 2, true, 40, true, 3, false, 0, true).setPreferredFrameDuration(10f).build();
        Eq eq = new Eq(true, true, 40);
        for (int i = 0; i < 40; i++) {
            float lo = freqAt(i / 40f), hi = freqAt((i + 1) / 40f);
            eq.setBand(i, new EqBand(true, hi, gainAt((float) Math.sqrt(lo * hi))));
        }
        cfg.setPreEqAllChannelsTo(eq);
        Mbc mbc = new Mbc(true, true, 3);
        //                          cut  att  rel  ratio thr  knee gate exp pre post
        mbc.setBand(0, bass(1)); // bass: slow attack = no waveform distortion
        mbc.setBand(1, mid());
        mbc.setBand(2, new MbcBand(true, 20000, 2,  100, 3f, -18, 6, -90, 1, 0, 2)); // close to mids: treble over bass = tinny
        cfg.setMbcAllChannelsTo(mbc);
        cfg.setLimiterAllChannelsTo(new Limiter(true, true, 0, 1f, 150, 50, -1.0f, 0)); // near brick-wall, 1 dB headroom; 150 ms release = no bass-waveform distortion
        cfg.setInputGainAllChannelsTo(inputGain(1));
        DynamicsProcessing dp = new DynamicsProcessing(Integer.MAX_VALUE, 0, cfg);
        dp.setEnabled(true);
        return dp;
    }

    static MbcBand bass(float v) { return new MbcBand(true, 250, 20, 250, 4f, -20, 6, -90, 1, 0, bassPost(v)); } // firm + slow: bass can't drive the limiter

    static void tune(DynamicsProcessing dp, float v) {
        dp.setInputGainAllChannelsTo(silent ? SILENT : inputGain(v));
        dp.setMbcBandAllChannelsTo(0, bass(v));
        dp.setMbcBandAllChannelsTo(1, mid());
    }

    static boolean onSpeaker(AudioManager am) {
        for (AudioDeviceInfo d : am.getDevices(2)) if (EXTERNAL.contains(d.getType())) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("test")) {
            if (Math.abs(gainAt(200) + 4) > 0.01 || Math.abs(gainAt(10) + 32) > 0.01 || Math.abs(gainAt(20000) + 3) > 0.01
                    || gainAt(1000) > -17 || gainAt(1000) < -18.5) throw new AssertionError("curve " + gainAt(1000));
            if (inputGain(0) != 14 || inputGain(1) != 27 || bassPost(0) != 7 || bassPost(1) != 3) throw new AssertionError("volume tracking");
            if (!silence(0, false) || silence(0, true) || silence(1, false)) throw new AssertionError("silence at 0");
            preset = "bass"; if (bassPost(1) != 7) throw new AssertionError("bass preset");
            preset = "night"; if (inputGain(1) != 22 || bassPost(1) != 0) throw new AssertionError("night preset"); preset = "std";
            if (retryMs(0) != 0 || retryMs(1) != 2000 || retryMs(4) != 16000 || retryMs(50) != 30000) throw new AssertionError("retry backoff");
            System.out.println("ok"); return;
        }
        android.os.Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        java.lang.reflect.Constructor<?> c = at.getDeclaredConstructor(); c.setAccessible(true);
        Object thread = c.newInstance();
        java.lang.reflect.Field f = at.getDeclaredField("sCurrentActivityThread"); f.setAccessible(true); f.set(null, thread);
        android.content.Context ctx = (android.content.Context) at.getMethod("getSystemContext").invoke(thread);
        AudioManager am = (AudioManager) ctx.getSystemService("audio");
        DynamicsProcessing dp = null;
        int lastVol = -1, tick = 0, fails = 0; long retryAt = 0;
        // Events instead of a blind 300 ms poll: output changes (public API) and volume changes (VolumeGroupCallback, system API) wake the
        // loop at once. The 300 ms poll only slows to a 1 s safety check (audioserver restart, lost control) once a volume event has
        // really arrived on this device; if the callbacks are missing or never fire, nothing changes
        android.os.HandlerThread ht = new android.os.HandlerThread("dspEvents"); ht.start(); android.os.Handler h = new android.os.Handler(ht.getLooper());
        try { am.registerAudioDeviceCallback(new android.media.AudioDeviceCallback() {
                public void onAudioDevicesAdded(AudioDeviceInfo[] a) { kick(false); } public void onAudioDevicesRemoved(AudioDeviceInfo[] r) { kick(false); } }, h); }
        catch (Throwable t) { System.out.println("device events unavailable: " + t); }
        try { am.registerVolumeGroupCallback(h::post, new AudioManager.VolumeGroupCallback() { public void onAudioVolumeGroupChanged(int group, int flags) { kick(true); } }); }
        catch (Throwable t) { System.out.println("volume events unavailable, polling: " + t); }
        Class<?> sys = Class.forName("android.provider.Settings$System"); Object cr = ctx.getClass().getMethod("getContentResolver").invoke(ctx);
        java.lang.reflect.Method gs = sys.getMethod("getString", Class.forName("android.content.ContentResolver"), String.class);
        while (true) {
            if (tick++ % 3 == 0) try { String ps = (String) gs.invoke(null, cr, "thor_dsp_preset"); if (ps == null || !Arrays.asList("bass", "voice", "night").contains(ps)) ps = "std";
                if (!ps.equals(preset)) { preset = ps; lastVol = -1; System.out.println("preset " + ps); } } catch (Throwable t) { }
            boolean want = onSpeaker(am), ok = false;
            if (dp != null) try { ok = dp.getEnabled() && dp.hasControl(); if (!ok && fails == 0) System.out.println(System.currentTimeMillis() + " lost the effect (enabled=" + dp.getEnabled() + ", control=" + dp.hasControl() + ")"); } catch (Throwable t) { System.out.println(System.currentTimeMillis() + " effect gone: " + t); }
            long now = System.currentTimeMillis();
            if (want && !ok && now >= retryAt) { // first start, audioserver restart, or another app took the effect
                if (dp != null) try { dp.release(); } catch (Throwable t) {}
                dp = null;
                lastVol = -1;
                // no control (another app owns the session-0 effect) or create failing (audioserver down): retried backed off, not
                // released and recreated every 300 ms (audio churn, endless log)
                boolean got = false;
                try { dp = create(); got = dp.hasControl(); } catch (Throwable t) { if (fails < 3 || fails % 20 == 0) System.out.println("create failed: " + t); }
                fails = got ? 0 : fails + 1; retryAt = now + retryMs(fails);
                if (got || fails <= 3 || fails % 20 == 0) System.out.println(now + (got ? " on, control=true" : " no control (" + fails + "x), retry in " + retryMs(fails) / 1000 + " s"));
            } else if (!want && dp != null) {
                try { dp.release(); } catch (Throwable t) {}
                dp = null; fails = 0; retryAt = 0;
                System.out.println(System.currentTimeMillis() + " off (external output)");
            }
            int vol = am.getStreamVolume(3); // STREAM_MUSIC
            boolean si = vol == 0 && silence(vol, alarmOn(am)); if (si != silent) { silent = si; lastVol = -1; System.out.println(si ? "volume 0: speakers silent" : "sound on"); }
            if (dp != null && vol != lastVol) try { tune(dp, vol / (float) am.getStreamMaxVolume(3)); lastVol = vol; System.out.println("vol " + vol); } catch (Throwable t) { System.out.println("tune failed: " + t); lastVol = vol; } // retried at the next volume change or recreate, not every loop
            synchronized (wake) { if (!kicked) wake.wait(volEvents ? 1000 : 300); kicked = false; }
        }
    }
    static long retryMs(int fails) { return fails == 0 ? 0 : Math.min(30000, 1000L << Math.min(fails, 5)); }
    static final Object wake = new Object(); static boolean kicked; static volatile boolean volEvents;
    static void kick(boolean vol) { if (vol && !volEvents) { volEvents = true; System.out.println("volume events seen: safety check every 1 s"); } synchronized (wake) { kicked = true; wake.notifyAll(); } }
}
