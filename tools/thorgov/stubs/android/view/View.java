package android.view;
public class View { public int getVisibility() { return 0; }
  public ViewGroup.LayoutParams getLayoutParams() { return null; }
  public View(android.content.Context c) {}
  public interface OnTouchListener { boolean onTouch(View v, MotionEvent e); }
  public void setOnTouchListener(OnTouchListener l) {}
  public void setBackgroundColor(int c) {}
  public void setVisibility(int v) {}
  public void setAlpha(float a) {}
  public final void measure(int w, int h) {} public void layout(int l, int t, int r, int b) {} public void invalidate() {}
  protected void onDraw(android.graphics.Canvas c) {} public boolean dispatchKeyEvent(KeyEvent e) { return false; } public void setFocusable(boolean b) {} public void invalidate(int l, int t, int r, int b) {} public void setFocusableInTouchMode(boolean b) {} public final boolean requestFocus() { return true; } public boolean onTouchEvent(MotionEvent e) { return false; }
  public final int getWidth() { return 0; } public final int getHeight() { return 0; }
  public ViewPropertyAnimator animate() { return null; } public float getAlpha() { return 1; } public void setScaleX(float s) {} public void setScaleY(float s) {} public void setTranslationY(float y) {} public boolean post(Runnable r) { return true; } public boolean postDelayed(Runnable r, long d) { return true; }
}
