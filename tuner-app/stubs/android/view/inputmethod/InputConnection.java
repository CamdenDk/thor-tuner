package android.view.inputmethod;
public interface InputConnection {
  boolean commitText(CharSequence t, int pos);
  CharSequence getTextBeforeCursor(int n, int flags);
  int getCursorCapsMode(int reqModes);
  boolean performEditorAction(int action);
}
