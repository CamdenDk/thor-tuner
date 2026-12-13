package android.media;
public class AudioManager { public AudioDeviceInfo[] getDevices(int f) { return null; } public int getStreamVolume(int s) { return 0; } public int getStreamMaxVolume(int s) { return 0; }
    public void registerAudioDeviceCallback(AudioDeviceCallback cb, android.os.Handler h) { }
    public void registerVolumeGroupCallback(java.util.concurrent.Executor e, VolumeGroupCallback cb) { } // @SystemApi (Android 11+)
    public static abstract class VolumeGroupCallback { public void onAudioVolumeGroupChanged(int group, int flags) { } } }
