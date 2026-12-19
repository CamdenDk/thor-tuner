package android.graphics;
public class Path { public enum Direction { CW, CCW } public enum FillType { WINDING, EVEN_ODD, INVERSE_WINDING, INVERSE_EVEN_ODD } public void setFillType(FillType f) {} public void addRect(float l, float t, float r, float b, Direction d) {} public void reset() {} public void moveTo(float x, float y) {} public void lineTo(float x, float y) {} public void close() {}
  public enum Op { DIFFERENCE, INTERSECT, UNION, XOR, REVERSE_DIFFERENCE } public boolean op(Path path, Op op) { return true; }
  public void addRoundRect(float l, float t, float r, float b, float rx, float ry, Direction d) {}   public void addRoundRect(RectF r, float rx, float ry, Direction d) {}
}
