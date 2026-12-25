package android.view;
public interface WindowManager {
  void addView(View v, ViewGroup.LayoutParams p);
  void removeView(View v);  void removeViewImmediate(View v);
  class LayoutParams extends ViewGroup.LayoutParams {
    public LayoutParams(int w, int h, int type, int flags, int format) { super(w, h); }
    public final void setTitle(CharSequence t) {}
  }
}
