package android.os;
public abstract class FileObserver { public FileObserver(String path, int mask) {} public abstract void onEvent(int event, String path); public void startWatching() {} public void stopWatching() {} }
