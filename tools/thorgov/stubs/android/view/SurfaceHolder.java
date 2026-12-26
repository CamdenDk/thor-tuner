package android.view;
public interface SurfaceHolder { interface Callback { void surfaceCreated(SurfaceHolder h); void surfaceChanged(SurfaceHolder h, int f, int w, int ht); void surfaceDestroyed(SurfaceHolder h); } void addCallback(Callback c); void setFixedSize(int w, int h); Surface getSurface(); }
