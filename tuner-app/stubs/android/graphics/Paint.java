package android.graphics;
public class Paint {
  public enum Style { FILL, STROKE, FILL_AND_STROKE } public enum Cap { BUTT, ROUND, SQUARE } public void setStrokeCap(Cap c) {} public enum Align { LEFT, CENTER, RIGHT }
  public void setColor(int c) {} public void setTextSize(float s) {} public void setAntiAlias(boolean a) {} public void setStyle(Style s) {} public void setStrokeWidth(float w) {}
  public void setTextAlign(Align a) {} public float measureText(String s) { return 0; } public float ascent() { return 0; } public float descent() { return 0; } public Typeface setTypeface(Typeface t) { return t; }
}
