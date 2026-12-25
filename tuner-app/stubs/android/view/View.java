package android.view;
public class View {
  public View(android.content.Context c) {}
  public void setBackgroundColor(int c) {} public boolean post(Runnable r) { return true; } public void setSystemUiVisibility(int v) {}
  public boolean postDelayed(Runnable r, long ms) { return true; } public boolean removeCallbacks(Runnable r) { return true; }
  protected void onDraw(android.graphics.Canvas c) {} protected void onMeasure(int w, int h) {} protected final void setMeasuredDimension(int w, int h) {}
  protected void onSizeChanged(int w, int h, int ow, int oh) {}
  public boolean onTouchEvent(MotionEvent e) { return false; } public void invalidate() {} public boolean performHapticFeedback(int c) { return false; }
  public boolean isAttachedToWindow() { return false; } public final android.content.res.Resources getResources() { return null; }
  public final int getWidth() { return 0; } public final int getHeight() { return 0; }
}
