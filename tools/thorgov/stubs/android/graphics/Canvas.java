package android.graphics;
public class Canvas { public boolean clipRect(float l, float t, float r, float b) { return true; }
  public Canvas() {} public Canvas(Bitmap b) {} public boolean clipPath(Path p) { return true; }
  public void drawColor(int c) {} public void drawBitmap(Bitmap b, float x, float y, Paint p) {}
  public int getSaveCount() { return 0; } public void restoreToCount(int n) {} public int save() { return 0; } public void restore() {} public void translate(float dx, float dy) {} public void scale(float sx, float sy) {} public void scale(float sx, float sy, float px, float py) {} public int saveLayerAlpha(float l, float t, float r, float b, int a) { return 0; }
  public void drawPath(Path p, Paint q) {}
  public void drawRect(float l, float t, float r, float b, Paint p) {}
  public void drawRoundRect(float l, float t, float r, float b, float rx, float ry, Paint p) {}
  public void drawCircle(float x, float y, float r, Paint p) {}
  public void drawText(String s, float x, float y, Paint p) {}
  public void drawBitmap(Bitmap b, Rect src, RectF dst, Paint p) {} public void drawRoundRect(RectF r, float rx, float ry, Paint p) {} public void drawArc(RectF o, float s, float sw, boolean c, Paint p) {} public void drawLine(float a, float b, float c, float d, Paint p) {} public void rotate(float d, float x, float y) {}
}
