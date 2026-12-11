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
        dp.setInputGainAllChannelsTo(inputGain(v));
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
            preset = "bass"; if (bassPost(1) != 7) throw new AssertionError("bass preset");
            preset = "night"; if (inputGain(1) != 22 || bassPost(1) != 0) throw new AssertionError("night preset"); preset = "std";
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
        int lastVol = -1, tick = 0;
        Class<?> sys = Class.forName("android.provider.Settings$System"); Object cr = ctx.getClass().getMethod("getContentResolver").invoke(ctx);
        java.lang.reflect.Method gs = sys.getMethod("getString", Class.forName("android.content.ContentResolver"), String.class);
        while (true) {
            if (tick++ % 3 == 0) try { String ps = (String) gs.invoke(null, cr, "thor_dsp_preset"); if (ps == null || !Arrays.asList("bass", "voice", "night").contains(ps)) ps = "std";
                if (!ps.equals(preset)) { preset = ps; lastVol = -1; System.out.println("preset " + ps); } } catch (Throwable t) { }
            boolean want = onSpeaker(am), ok = false;
            if (dp != null) try { ok = dp.getEnabled() && dp.hasControl(); } catch (Throwable t) {}
            if (want && !ok) { // first start, audioserver restart, or another app took the effect
                if (dp != null) try { dp.release(); } catch (Throwable t) {}
                dp = null;
                lastVol = -1;
                try { dp = create(); System.out.println(System.currentTimeMillis() + " on, control=" + dp.hasControl()); }
                catch (Throwable t) { System.out.println("create failed: " + t); }
            } else if (!want && dp != null) {
                try { dp.release(); } catch (Throwable t) {}
                dp = null;
                System.out.println(System.currentTimeMillis() + " off (external output)");
            }
            int vol = am.getStreamVolume(3); // STREAM_MUSIC
            if (dp != null && vol != lastVol) try { tune(dp, vol / (float) am.getStreamMaxVolume(3)); lastVol = vol; System.out.println("vol " + vol); } catch (Throwable t) { System.out.println("tune failed: " + t); }
            Thread.sleep(300);
        }
    }
}
