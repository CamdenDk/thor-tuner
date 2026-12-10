package dev.claude.thortuner;

import android.app.Activity;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;

// Black screen the governor opens on the bottom display while a game only uses the top one. Unlike an overlay, an
// opaque activity makes Android stop Cocoon's bottom-screen activity, so it stops drawing (it used ~60% of a big core
// rendering under the old overlay). Not focusable: the game keeps the gamepad and keyboard. Double tap = close it;
// the governor sees it gone and leaves the bottom screen on until the game changes.
public class BlankActivity extends Activity {
    long lastDown; float downX, downY;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(8 | 1024); // NOT_FOCUSABLE | FULLSCREEN
        View v = new View(this);
        v.setBackgroundColor(0xFF000000);
        v.setSystemUiVisibility(0x1706); // immersive sticky, hide bars
        setContentView(v);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == 0) { // ACTION_DOWN
            long t = e.getEventTime();
            if (t - lastDown < 400 && Math.abs(e.getX() - downX) < 200 && Math.abs(e.getY() - downY) < 200) finish();
            lastDown = t; downX = e.getX(); downY = e.getY();
        }
        return true; // swallow: nothing underneath gets taps
    }

    @Override public void onBackPressed() {} // never closed by a stray back key
}
