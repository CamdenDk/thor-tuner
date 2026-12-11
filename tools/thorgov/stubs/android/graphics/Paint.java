package android.graphics;
public class Paint {
  public Paint() {} public Paint(int flags) {}
  public enum Style { FILL, STROKE, FILL_AND_STROKE }
  public enum Join { MITER, ROUND, BEVEL }
  public void setStrokeJoin(Join j) {}
  public float measureText(String s) { return 0; }
  public void setColor(int c) {} public void setTextSize(float s) {} public void setAntiAlias(boolean a) {} public void setFakeBoldText(boolean b) {}
  public Typeface setTypeface(Typeface t) { return t; } public void setShadowLayer(float r, float dx, float dy, int c) {} public void clearShadowLayer() {}
  public void setStyle(Style s) {} public void setStrokeWidth(float w) {} public void setLetterSpacing(float s) {} public Shader setShader(Shader s) { return s; }
}
