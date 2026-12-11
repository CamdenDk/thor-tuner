package android.animation;
public class ValueAnimator extends Animator { public interface AnimatorUpdateListener { void onAnimationUpdate(ValueAnimator a); }
  public static ValueAnimator ofFloat(float... v) { return null; } public ValueAnimator setDuration(long d) { return this; } public void setInterpolator(TimeInterpolator i) {}
  public void addUpdateListener(AnimatorUpdateListener l) {} public Object getAnimatedValue() { return null; } public void setStartDelay(long d) {} public static float getDurationScale() { return 1; } }
