package android.graphics;
public class Bitmap { public enum Config { ARGB_8888 } public static Bitmap createBitmap(int w, int h, Config c) { return null; } public int getPixel(int x, int y) { return 0; } public Bitmap copy(Config c, boolean m) { return null; } public void recycle() {} public void eraseColor(int c) {} public void setPixels(int[] p, int o, int st, int x, int y, int w, int h) {} public void getPixels(int[] p, int o, int st, int x, int y, int w, int h) {}   public int getWidth() { return 0; } public int getHeight() { return 0; }
  public enum CompressFormat { JPEG, PNG }
  public boolean compress(CompressFormat f, int q, java.io.OutputStream o) { return false; }
  public static Bitmap createScaledBitmap(Bitmap b, int w, int h, boolean f) { return null; }
}
