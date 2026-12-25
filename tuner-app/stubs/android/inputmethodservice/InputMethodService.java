package android.inputmethodservice;
public class InputMethodService extends android.content.Context {
  public void onCreate() {} public void onDestroy() {}
  public android.view.View onCreateInputView() { return null; }
  public boolean onEvaluateFullscreenMode() { return false; }
  public void onStartInputView(android.view.inputmethod.EditorInfo i, boolean restarting) {}
  public void onFinishInputView(boolean finishing) {}
  public android.view.inputmethod.InputConnection getCurrentInputConnection() { return null; }
  public void setInputView(android.view.View v) {}
  public void requestHideSelf(int flags) {}
  public void sendDownUpKeyEvents(int keyCode) {}
}
