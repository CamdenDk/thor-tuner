package dev.claude.thortuner;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.inputmethodservice.InputMethodService;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.io.File;

// Thor Keys: the soft keyboard on the bottom screen. The IME's own window on the top screen is 0 px tall, so the app or
// game keeps its whole screen; the keys are an overlay on the bottom display that never takes focus, so the app on top
// keeps the text field and its input connection. files/kb_up exists while it is up: ThorGov hides Thor Manager then.
public class KeysIme extends InputMethodService {
    WindowManager wm; Keys keys; File flag;

    @Override public void onCreate() { super.onCreate(); flag = new File(getFilesDir(), "kb_up"); flag.delete(); }
    @Override public View onCreateInputView() { return new Zero(this); }
    @Override public boolean onEvaluateFullscreenMode() { return false; } // landscape top screen: never the full-screen extract view
    @Override public void onStartInputView(EditorInfo ei, boolean restarting) { super.onStartInputView(ei, restarting); show(ei); }
    @Override public void onFinishInputView(boolean finishing) { hide(); super.onFinishInputView(finishing); }
    @Override public void onDestroy() { hide(); super.onDestroy(); }

    void show(EditorInfo ei) {
        if (keys == null) {
            Display d = bottom(); if (d == null) return;
            Context c = createDisplayContext(d);
            wm = (WindowManager) c.getSystemService("window");
            Keys k = new Keys(c, this);
            // APPLICATION_OVERLAY; NOT_FOCUSABLE | LAYOUT_IN_SCREEN | LAYOUT_NO_LIMITS | HARDWARE_ACCELERATED; opaque
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-1, -1, 2038, 8 | 256 | 512 | 0x01000000, -1);
            lp.setTitle("ThorKeys");
            try { wm.addView(k, lp); keys = k; } catch (Throwable t) { return; } // no overlay permission: nothing shown
        }
        keys.setMode(ei);
        try { flag.createNewFile(); } catch (Exception e) { }
    }
    void hide() {
        Keys k = keys; keys = null;
        if (k != null) try { wm.removeView(k); } catch (Throwable t) { }
        if (flag != null) flag.delete();
    }
    Display bottom() { // the Thor's second panel: the first presentation display
        DisplayManager dm = (DisplayManager) getSystemService("display");
        for (Display d : dm.getDisplays("android.hardware.display.category.PRESENTATION")) if (d.getDisplayId() != 0) return d;
        return null;
    }

    static class Zero extends View {
        Zero(Context c) { super(c); }
        @Override protected void onMeasure(int w, int h) { setMeasuredDimension(0, 0); }
    }

    static final String SHIFT = "⇧", BACK = "⌫", SYM = "?123", ABC = "ABC", MORE = "=\\<", SPACE = " ", ENTER = "\n", LEFT = "←", RIGHT = "→", HIDE = "⌄";
    // rows of keys; a row's widths in key units (10 = full width), null = 1 each
    static final String[][][] ROWS = {
        {{"1","2","3","4","5","6","7","8","9","0"}, {"q","w","e","r","t","y","u","i","o","p"}, {"a","s","d","f","g","h","j","k","l"},
         {SHIFT,"z","x","c","v","b","n","m",BACK}, {SYM,",",LEFT,SPACE,RIGHT,".",ENTER}},
        {{"1","2","3","4","5","6","7","8","9","0"}, {"@","#","$","_","&","-","+","(",")","/"}, {"*","\"","'",":",";","!","?","=","%"},
         {MORE,"~","`","|","^","\\","[","]",BACK}, {ABC,"<",LEFT,SPACE,RIGHT,">",ENTER}},
        {{"1","2","3","4","5","6","7","8","9","0"}, {"£","€","¥","¢","©","®","™","°","{","}"}, {"÷","×","√","π","¶","§","…","¿","¡"},
         {SYM,"«","»","“","”","‘","’","•",BACK}, {ABC,"<",LEFT,SPACE,RIGHT,">",ENTER}},
        {{"1","2","3","+"}, {"4","5","6","-"}, {"7","8","9",BACK}, {ABC,"0",".",ENTER}}};
    static final float[][][] WIDTHS = {
        {null, null, null, {1.5f,1,1,1,1,1,1,1,1.5f}, {1.3f,1,0.9f,3.5f,0.9f,1,1.4f}},
        {null, null, null, {1.5f,1,1,1,1,1,1,1,1.5f}, {1.3f,1,0.9f,3.5f,0.9f,1,1.4f}},
        {null, null, null, {1.5f,1,1,1,1,1,1,1,1.5f}, {1.3f,1,0.9f,3.5f,0.9f,1,1.4f}},
        {null, null, null, null}};

    static class Keys extends View {
        static final int BLACK = 0xFF000000, WHITE = 0xFFFFFFFF, LINE = 0xFF2C2C2C, MUTE = 0xFF7A7A7A;
        final KeysIme ime; final Paint p = new Paint(); final Typeface tf = Typeface.create(Typeface.DEFAULT, 500, false);
        final float[][] kx = new float[64][]; final String[] kl = new String[64]; int n = -1;
        final int[] down = {-1,-1,-1,-1,-1,-1,-1,-1,-1,-1}; // pointer id -> key
        int layer, inputType, action; boolean shift, caps, multi, secret; long shiftAt; String preview = "", hint = "";
        final Runnable rep = new Runnable() { public void run() { ime.sendDownUpKeyEvents(67); refresh(); postDelayed(this, 50); } };

        Keys(Context c, KeysIme ime) { super(c); this.ime = ime; p.setAntiAlias(true); p.setTypeface(tf); p.setTextAlign(Paint.Align.CENTER); }

        void setMode(EditorInfo ei) {
            inputType = ei == null ? 1 : ei.inputType;
            int cls = inputType & 15, var = inputType & 0xff0;
            layer = cls == 2 || cls == 3 || cls == 4 ? 3 : 0; // number, phone, date/time: the number pad
            secret = cls == 1 && (var == 0x80 || var == 0x90 || var == 0xe0) || cls == 2 && var == 0x10;
            multi = cls == 1 && (inputType & 0x20000) != 0;
            int opt = ei == null ? 0 : ei.imeOptions;
            action = (opt & 0x40000000) != 0 ? 0 : opt & 0xff; // IME_FLAG_NO_ENTER_ACTION: plain enter
            hint = ei == null || ei.hintText == null ? "" : ei.hintText.toString();
            caps = false; n = -1; refresh(); autoShift();
        }
        InputConnection ic() { return ime.getCurrentInputConnection(); }
        void autoShift() { if (caps || layer != 0) return; InputConnection c = ic(); shift = c != null && c.getCursorCapsMode(inputType) != 0; invalidate(); }
        void refresh() {
            InputConnection c = ic(); CharSequence t = c == null ? null : c.getTextBeforeCursor(80, 0);
            String s = t == null ? "" : t.toString(); int nl = s.lastIndexOf('\n'); if (nl >= 0) s = s.substring(nl + 1);
            if (secret) { StringBuilder b = new StringBuilder(); for (int i = 0; i < s.length(); i++) b.append('•'); s = b.toString(); }
            preview = s; invalidate();
        }
        String enterLabel() { switch (action) { case 2: return "Go"; case 3: return "Search"; case 4: return "Send"; case 5: return "Next"; case 6: return "Done"; case 7: return "Back"; default: return "⏎"; } }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) { n = -1; }
        void layout() {
            int W = getWidth(), H = getHeight(); n = 0; if (W == 0 || H == 0) return;
            float bar = H * 0.12f, pad = Math.min(W, H) * 0.007f;
            add(W - bar * 1.3f, 0, W, bar, HIDE);
            String[][] rows = ROWS[layer]; float[][] ws = WIDTHS[layer]; float rh = (H - bar) / rows.length;
            for (int r = 0; r < rows.length; r++) {
                String[] row = rows[r]; float[] w = ws[r]; float tot = 0;
                for (int i = 0; i < row.length; i++) tot += w == null ? 1 : w[i];
                float unit = W / Math.max(layer == 3 ? 4 : 10, tot), x = (W - tot * unit) / 2, y = bar + r * rh;
                for (int i = 0; i < row.length; i++) { float kw = (w == null ? 1 : w[i]) * unit; add(x + pad, y + pad, x + kw - pad, y + rh - pad, row[i]); x += kw; }
            }
        }
        void add(float l, float t, float r, float b, String s) { if (n < kx.length) { kx[n] = new float[]{l, t, r, b}; kl[n++] = s; } }
        int hit(float x, float y) { // nearest key centre within its row: gaps between keys still type
            int best = -1; float bd = Float.MAX_VALUE;
            for (int i = 0; i < n; i++) { float[] k = kx[i]; if (y < k[1] - 12 || y > k[3] + 12) continue;
                float d = x < k[0] ? k[0] - x : x > k[2] ? x - k[2] : 0; if (d < bd) { bd = d; best = i; } }
            return bd < 40 ? best : -1;
        }
        boolean held(int k) { for (int d : down) if (d == k) return true; return false; }

        @Override protected void onDraw(Canvas c) {
            if (n < 0) layout();
            c.drawColor(BLACK);
            int W = getWidth(), H = getHeight(); float bar = H * 0.12f;
            // preview line: what you are typing, newest at the right edge
            p.setTextAlign(Paint.Align.LEFT); p.setStyle(Paint.Style.FILL); p.setTextSize(bar * 0.4f);
            String s = preview.isEmpty() ? hint : preview + "▏"; p.setColor(preview.isEmpty() ? MUTE : WHITE);
            float avail = W - bar * 1.4f - bar * 0.3f; while (s.length() > 1 && p.measureText(s) > avail) s = s.substring(1);
            c.drawText(s, bar * 0.3f, bar / 2 - (p.ascent() + p.descent()) / 2, p);
            p.setColor(LINE); c.drawRect(0, bar - 2, W, bar, p);
            p.setTextAlign(Paint.Align.CENTER);
            for (int i = 0; i < n; i++) {
                float[] k = kx[i]; String l = kl[i]; boolean on = held(i) || l.equals(SHIFT) && (shift || caps);
                float rad = (k[3] - k[1]) * 0.18f;
                if (!l.equals(HIDE)) {
                    p.setStyle(on ? Paint.Style.FILL : Paint.Style.STROKE); p.setStrokeWidth(2); p.setColor(on ? WHITE : LINE);
                    c.drawRoundRect(k[0], k[1], k[2], k[3], rad, rad, p);
                }
                p.setStyle(Paint.Style.FILL);
                String t = l.equals(ENTER) ? enterLabel() : l.equals(SPACE) ? "" : l.equals(SHIFT) && caps ? "⇪" : l.length() == 1 && (shift || caps) && layer == 0 ? l.toUpperCase() : l;
                boolean word = t.length() > 1; float kh = k[3] - k[1];
                p.setTextSize(word ? kh * 0.28f : kh * 0.42f); p.setColor(on ? BLACK : l.equals(HIDE) ? MUTE : WHITE);
                c.drawText(t, (k[0] + k[2]) / 2, (k[1] + k[3]) / 2 - (p.ascent() + p.descent()) / 2, p);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == 0 || a == 5) { // a finger down: the key lights up; backspace fires now and repeats while held
                int i = e.getActionIndex(), id = e.getPointerId(i); if (id >= down.length) return true;
                int k = hit(e.getX(i), e.getY(i)); down[id] = k;
                if (k >= 0) { performHapticFeedback(3); if (kl[k].equals(BACK)) { ime.sendDownUpKeyEvents(67); refresh(); postDelayed(rep, 400); } }
                invalidate();
            } else if (a == 2) { // sliding moves to the key under the finger (not off backspace: it is repeating)
                for (int j = 0; j < e.getPointerCount(); j++) { int id = e.getPointerId(j); if (id >= down.length || down[id] < 0 || kl[down[id]].equals(BACK)) continue;
                    int k = hit(e.getX(j), e.getY(j)); if (k >= 0 && k != down[id]) { down[id] = k; invalidate(); } }
            } else if (a == 1 || a == 6) { // released: the key types
                int i = e.getActionIndex(), id = e.getPointerId(i); if (id >= down.length) return true;
                int k = down[id]; down[id] = -1; if (k >= 0) release(kl[k]);
                if (a == 1) java.util.Arrays.fill(down, -1);
                invalidate();
            } else if (a == 3) { java.util.Arrays.fill(down, -1); removeCallbacks(rep); invalidate(); }
            return true;
        }
        void release(String l) {
            InputConnection c = ic();
            switch (l) {
                case BACK: removeCallbacks(rep); autoShift(); return;
                case HIDE: ime.requestHideSelf(0); return;
                case SHIFT: long now = System.currentTimeMillis();
                    if (caps) { caps = false; shift = false; } else if (shift && now - shiftAt < 400) caps = true; else shift = !shift;
                    shiftAt = now; invalidate(); return;
                case SYM: layer = 1; n = -1; invalidate(); return;
                case MORE: layer = 2; n = -1; invalidate(); return;
                case ABC: layer = 0; n = -1; autoShift(); invalidate(); return;
                case LEFT: ime.sendDownUpKeyEvents(21); refresh(); return;
                case RIGHT: ime.sendDownUpKeyEvents(22); refresh(); return;
                case ENTER:
                    if (c == null) return;
                    // the field's action wins even on multi-line fields (Play Store search is multi-line + SEARCH); action is 0 when NO_ENTER_ACTION
                    if (action < 2) { if (multi) c.commitText("\n", 1); else ime.sendDownUpKeyEvents(66); } else if (!c.performEditorAction(action)) ime.sendDownUpKeyEvents(66);
                    refresh(); autoShift(); return;
            }
            if (c == null) return;
            String t = layer == 0 && (shift || caps) ? l.toUpperCase() : l;
            c.commitText(t, 1);
            if (shift && !caps) shift = false;
            refresh(); if (l.equals(SPACE) || l.equals(".")) autoShift();
        }
    }
}
