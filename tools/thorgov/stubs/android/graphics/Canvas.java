package android.graphics;
public class Canvas {
  public Canvas() {} public Canvas(Bitmap b) {} public boolean clipPath(Path p) { return true; }
  public void drawColor(int c) {} public void drawBitmap(Bitmap b, float x, float y, Paint p) {}
  public int save() { return 0; } public void restore() {} public void translate(float dx, float dy) {} public void scale(float sx, float sy) {}
  public void drawPath(Path p, Paint q) {}
  public void drawRect(float l, float t, float r, float b, Paint p) {}
  public void drawRoundRect(float l, float t, float r, float b, float rx, float ry, Paint p) {}
  public void drawCircle(float x, float y, float r, Paint p) {}
  public void drawText(String s, float x, float y, Paint p) {}
}
