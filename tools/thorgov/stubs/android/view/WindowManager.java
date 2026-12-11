package android.view;
public interface WindowManager {
  void addView(View v, ViewGroup.LayoutParams p);
  void removeView(View v);
  void updateViewLayout(View v, ViewGroup.LayoutParams p);
  class LayoutParams extends ViewGroup.LayoutParams {
    public int gravity, x, y, privateFlags, flags; public float alpha;
    public LayoutParams(int w, int h, int type, int flags, int format) { super(w, h); }
    public final void setTitle(CharSequence t) {}
  }
}
