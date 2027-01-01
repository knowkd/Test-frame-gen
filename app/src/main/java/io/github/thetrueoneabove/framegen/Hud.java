// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.thetrueoneabove.framegen;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.PowerManager;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;
import android.net.TrafficStats;
import android.os.SystemClock;

import java.util.Locale;

/** Small fps / status read-out updated twice per second. */
final class Hud {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final TextView view;
    private final NativeEngine engine;
    private Graph graph; // null unless "Performance graph" is on
    private boolean running;
    private int ticks;
    private float tempC = Float.NaN;
    private float headroom = Float.NaN;

    /** Most recent read-out (also after a session ended) for the assistant's diagnostics. */
    static volatile String lastReport;
    static volatile long lastReportAt;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            float[] s = engine.stats();
            String report = format(s, engine.status());
            lastReport = report;
            lastReportAt = System.currentTimeMillis();
            if (graph != null) {
                if (ticks++ % 4 == 0) readThermals(); // headroom calls are rate-limited by the system
                graph.add(s[0], s[1], tempC);
                report += thermalLine(tempC, headroom);
                view.invalidateDrawable(graph);
            }
            view.setText(report);
            handler.postDelayed(this, 500);
        }
    };

    Hud(TextView view, NativeEngine engine) {
        this.view = view;
        this.engine = engine;
        view.setTextColor(Color.WHITE);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        view.setShadowLayer(3f, 1f, 1f, Color.BLACK);
        view.setBackgroundColor(0x990F0E0C); // warm table black, readable over any game
        int pad = (int) (4 * view.getResources().getDisplayMetrics().density);
        view.setPadding(pad * 2, pad, pad * 2, pad);
        view.setCompoundDrawablePadding(pad);
        view.setVisibility(View.GONE); // until apply()
    }

    /** Shows or hides the read-out and its graph, also while a game runs. */
    void apply(Prefs prefs) {
        if (prefs.showGraph() != (graph != null)) {
            graph = graph != null ? null : new Graph(view.getResources().getDisplayMetrics().density);
            ticks = 0;
            view.setCompoundDrawablesRelative(null, null, null, graph);
        }
        view.setVisibility(prefs.showHud() ? View.VISIBLE : View.GONE);
        if (prefs.showHud()) start();
        else stop();
    }

    /** Battery temperature (the sensor apps can read) and the system's throttling forecast. */
    private void readThermals() {
        Context ctx = view.getContext();
        Intent b = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int t = b != null ? b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE) : Integer.MIN_VALUE;
        tempC = t == Integer.MIN_VALUE ? Float.NaN : t / 10f;
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        if (pm != null) headroom = pm.getThermalHeadroom(10); // 1.0 = the system starts throttling
    }

    static String thermalLine(float tempC, float headroom) {
        String t = Float.isNaN(tempC) ? "battery -" : String.format(Locale.US, "battery %.1f\u00b0C", tempC);
        if (Float.isNaN(headroom)) return "\n" + t;
        String h = headroom >= 1f ? "  \u00b7  throttling" : String.format(Locale.US, "  \u00b7  thermal headroom %d%%",
                Math.round(Math.max(0f, 1f - headroom) * 100));
        return "\n" + t + h;
    }

    private void start() {
        if (running) return;
        running = true;
        handler.post(tick);
    }

    void stop() {
        running = false;
        handler.removeCallbacks(tick);
    }

static long lastTime = 0;
static long lastRx = 0;
static long lastTx = 0;
static String cachedSpeed = "↕ 0 KB/s";

static String netSpeed() {
    long now = SystemClock.elapsedRealtime();
    if (now - lastTime < 1000) {
        return cachedSpeed;
    }

    long nowRx = TrafficStats.getTotalRxBytes();
    long nowTx = TrafficStats.getTotalTxBytes();
    if (nowRx < 0 || nowTx < 0) {
        cachedSpeed = "↕ -- KB/s";
        lastTime = now;
        return cachedSpeed;
    }

    if (lastTime == 0) {
        lastTime = now;
        lastRx = nowRx;
        lastTx = nowTx;
        cachedSpeed = "↕ 0 KB/s";
        return cachedSpeed;
    }

    long dt = now - lastTime;
    long rx = (nowRx - lastRx) * 1000 / dt;
    long tx = (nowTx - lastTx) * 1000 / dt;
    long total = rx + tx; // 下行 + 上行

    lastTime = now;
    lastRx = nowRx;
    lastTx = nowTx;

    if (total >= 1024 * 1024) {
        cachedSpeed = String.format(Locale.US, "↕ %.2f MB/s", total / 1048576f);
    } else {
        long kb = total / 1024;
        cachedSpeed = String.format(Locale.US, "↕ %d KB/s", kb);
    }
    return cachedSpeed;
}
static String format(float[] s, String status) {
    String backend;
    switch ((int) s[3]) {
        case 1: backend = "LSFG"; break;
        case 2: backend = "Built-in"; break;
        case 3: backend = "CPU+GPU"; break;
        case 4: backend = "CPU"; break;
        case 5: backend = "ZeroFG"; break;
        case 6: backend = "Ghostframe"; break;
        case 7: backend = "Extrapolate"; break;
        case 8: backend = "Pan"; break;
        default: backend = "-";
    }
    return String.format(Locale.US, "%s\n%.0f → %.0f FPS\n%s", backend, s[0], s[1], netSpeed());
}
    /**
     * Last 60 s of game fps (blue), shown fps (white) and battery temperature (red, 25..50 degC
     * on the same height). Fps scale follows the highest value seen in the window.
     */
    static final class Graph extends Drawable {
        static final int N = 120; // 2 samples per second
        final float[] game = new float[N], shown = new float[N], temp = new float[N];
        int count, head;
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint grid = new Paint();
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float dp;

        Graph(float dp) {
            this.dp = dp;
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(1.5f * dp);
            line.setStrokeJoin(Paint.Join.ROUND);
            grid.setColor(0x40FFFFFF);
            grid.setStrokeWidth(dp);
            label.setColor(0xB3FFFFFF);
            label.setTextSize(9 * dp);
            setBounds(0, 0, (int) (240 * dp), (int) (60 * dp));
        }

        void add(float g, float s, float t) {
            game[head] = g;
            shown[head] = s;
            temp[head] = t;
            head = (head + 1) % N;
            count = Math.min(count + 1, N);
            invalidateSelf();
        }

        /** Top of the fps scale: the window's peak rounded up to 30, at least 60. */
        static float fpsScale(float[] a, float[] b, int count) {
            float m = 60f;
            for (int i = 0; i < count; i++) m = Math.max(m, Math.max(a[i], b[i]));
            return (float) Math.ceil(m / 30f) * 30f;
        }

        private float labelMax = -1;
        private String maxLabel = "";

        @Override
        public void draw(Canvas c) {
            float w = getBounds().width(), h = getBounds().height(), top = 10 * dp;
            float max = fpsScale(game, shown, count);
            c.drawLine(0, h, w, h, grid);
            c.drawLine(0, top, w, top, grid);
            if (max != labelMax) { // the scale moves in 30 fps steps, so format only on a change
                labelMax = max;
                maxLabel = String.format(Locale.US, "%.0f fps", max);
            }
            c.drawText(maxLabel, 0, top - 2 * dp, label);
            String t = "50\u00b0C";
            c.drawText(t, w - label.measureText(t), top - 2 * dp, label);
            plot(c, game, 0xFF6CA8FF, 0, max, w, h, top);
            plot(c, shown, Color.WHITE, 0, max, w, h, top);
            plot(c, temp, 0xFFFF7A69, 25f, 50f, w, h, top);
        }

        private void plot(Canvas c, float[] v, int color, float lo, float hi, float w, float h, float top) {
            if (count < 2) return;
            path.rewind();
            boolean open = false;
            for (int i = 0; i < count; i++) {
                float val = v[(head - count + i + N) % N];
                if (Float.isNaN(val)) { open = false; continue; }
                float x = w * (N - count + i) / (N - 1);
                float y = h - (h - top) * Math.max(0f, Math.min(1f, (val - lo) / (hi - lo)));
                if (open) path.lineTo(x, y); else path.moveTo(x, y);
                open = true;
            }
            line.setColor(color);
            c.drawPath(path, line);
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(ColorFilter cf) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return getBounds().width(); }
        @Override public int getIntrinsicHeight() { return getBounds().height(); }
    }
}
