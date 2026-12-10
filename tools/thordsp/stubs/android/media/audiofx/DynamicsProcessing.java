package android.media.audiofx;
// Compile-only stub; the real class comes from the device framework.
public class DynamicsProcessing {
  public DynamicsProcessing(int p, int s, Config c) {}
  public int setEnabled(boolean b) { return 0; }
  public boolean getEnabled() { return false; }
  public boolean hasControl() { return false; }
  public void release() {}
  public void setInputGainAllChannelsTo(float g) {}
  public void setMbcBandAllChannelsTo(int b, MbcBand m) {}
  public static class Config {
    public void setPreEqAllChannelsTo(Eq e) {}
    public void setMbcAllChannelsTo(Mbc m) {}
    public void setLimiterAllChannelsTo(Limiter l) {}
    public void setInputGainAllChannelsTo(float g) {}
    public static class Builder {
      public Builder(int v, int ch, boolean a, int b, boolean c, int d, boolean e, int f, boolean g) {}
      public Builder setPreferredFrameDuration(float f) { return this; }
      public Config build() { return null; }
    }
  }
  public static class Eq { public Eq(boolean a, boolean b, int n) {} public void setBand(int i, EqBand b) {} }
  public static class EqBand { public EqBand(boolean e, float f, float g) {} }
  public static class Mbc { public Mbc(boolean a, boolean b, int n) {} public void setBand(int i, MbcBand b) {} }
  public static class MbcBand { public MbcBand(boolean e, float cut, float att, float rel, float ratio, float thr, float knee, float gate, float exp, float pre, float post) {} }
  public static class Limiter { public Limiter(boolean a, boolean b, int link, float att, float rel, float ratio, float thr, float post) {} }
}
