package com.enginesim;

import android.app.Activity;
import android.content.Intent;
import android.graphics.*;
import android.os.Bundle;
import android.view.*;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.*;
import java.nio.*;

public class MainActivity extends Activity {
    static { System.loadLibrary("enginesim"); }
    native void load(float[] config, short[] impulse);
    native void start();
    native void stop();
    native void controls(boolean ignition, boolean starter, float throttle, float clutch, float brake, int gear);
    native void state(float[] out);

    static final String[] KEYS = {"cylinders", "bore_mm", "stroke_mm", "rod_mm", "redline", "chamber_cc", "flywheel_kg"};
    static final float[][] LIMITS = {{1, 6}, {50, 110}, {40, 110}, {90, 200}, {3000, 10000}, {20, 100}, {2, 30}};
    float[] config = {4, 86, 86, 143, 6500, 50, 8};
    boolean dirty = true, ignition, starter;
    float throttle, clutch, brake;
    int gear = -1;
    final float[] live = new float[133];
    Dash dash;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        String json = getPreferences(0).getString("engine", null);
        if (json != null) try { config = parse(json); } catch (Exception ignored) {}
        dash = new Dash();
        setContentView(dash);
    }
    @Override protected void onResume() {
        super.onResume();
        if (dirty) { load(config, impulse()); dirty = false; }
        send();
        start();
    }
    @Override protected void onPause() {
        throttle = clutch = brake = 0;
        starter = false;
        stop();
        super.onPause();
    }
    void send() { controls(ignition, starter, throttle, clutch, brake, gear); }

    float[] parse(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        float[] c = new float[KEYS.length];
        for (int i = 0; i < c.length; i++)
            c[i] = Math.max(LIMITS[i][0], Math.min(LIMITS[i][1], (float) o.getDouble(KEYS[i])));
        c[0] = Math.round(c[0]);
        c[3] = Math.max(c[3], c[2] * 1.4f);
        return c;
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (result != RESULT_OK || data == null) return;
        try (InputStream in = getContentResolver().openInputStream(data.getData())) {
            String json = new String(read(in), "UTF-8");
            config = parse(json);
            getPreferences(0).edit().putString("engine", json).apply();
            dirty = true;
            ignition = false;
            gear = -1;
        } catch (Exception e) {
            Toast.makeText(this, "Could not load engine: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
    static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        for (int n; (n = in.read(chunk)) > 0 && out.size() < 4_000_000; ) out.write(chunk, 0, n);
        return out.toByteArray();
    }
    short[] impulse() {
        try (InputStream in = getAssets().open("ir.wav")) {
            ByteBuffer b = ByteBuffer.wrap(read(in)).order(ByteOrder.LITTLE_ENDIAN);
            int at = 12;
            while (b.getInt(at) != 0x61746164) at += 8 + ((b.getInt(at + 4) + 1) & ~1);
            b.position(at + 8);
            short[] s = new short[Math.min(b.getInt(at + 4), b.remaining()) / 2];
            b.asShortBuffer().get(s);
            return s;
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    /** Original-style panel layout on a 1600 x 900 virtual canvas, centred on the screen. */
    class Dash extends View {
        static final int BG = 0xff0e1012, PINK = 0xfff394be, BLUE = 0xff77cee0, YELLOW = 0xfffdbd2e, RED = 0xffee4445, ORANGE = 0xfff4802a;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float scale = 1, left, top;
        Dash() { super(MainActivity.this); p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)); p.setStrokeCap(Paint.Cap.ROUND); }

        void text(Canvas c, String s, float x, float y, float size, int color) {
            p.setStyle(Paint.Style.FILL); p.setColor(color); p.setTextSize(size); p.setTextAlign(Paint.Align.CENTER);
            c.drawText(s, x, y, p);
        }
        void line(Canvas c, float x, float y, float x2, float y2, float w, int color) {
            p.setStyle(Paint.Style.FILL); p.setColor(color); p.setStrokeWidth(w); c.drawLine(x, y, x2, y2, p);
        }
        void dot(Canvas c, float x, float y, float r, int color) {
            p.setStyle(Paint.Style.FILL); p.setColor(color); c.drawCircle(x, y, r, p);
        }
        void panel(Canvas c, float l, float t, float r, float b, String title) {
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2); p.setColor(0xff8a8d92); c.drawRect(l, t, r, b, p);
            text(c, title, (l + r) / 2, t + 28, 22, Color.WHITE);
        }
        void gauge(Canvas c, float x, float y, float r, float frac, String label, float redFrom) {
            for (int i = 0; i <= 40; i++) {
                double a = Math.toRadians(135 + 6.75 * i);
                float cs = (float) Math.cos(a), sn = (float) Math.sin(a), in = i % 5 == 0 ? r - 14 : r - 7;
                line(c, x + in * cs, y + in * sn, x + r * cs, y + r * sn, 2, i / 40f >= redFrom ? RED : Color.WHITE);
            }
            double a = Math.toRadians(135 + 270 * Math.max(0, Math.min(1, frac)));
            line(c, x, y, x + (r - 18) * (float) Math.cos(a), y + (r - 18) * (float) Math.sin(a), 6, RED);
            text(c, label, x, y + r, r > 80 ? 34 : 24, Color.WHITE);
        }
        double lift(double cycle, double centre) {
            double d = Math.IEEEremainder(cycle - centre, 4 * Math.PI) / Math.toRadians(130);
            return Math.abs(d) < 1 ? Math.pow(Math.cos(d * Math.PI / 2), 2) : 0;
        }
        void engine(Canvas c) {
            int n = (int) config[0];
            int[][] order = {{0}, {0, 1}, {0, 2, 1}, {0, 2, 3, 1}, {0, 1, 3, 4, 2}, {0, 4, 2, 5, 1, 3}};
            float w = Math.min(760f / n, 190), h = w * 0.36f, r = 55, l = r * 2 * config[3] / config[2];
            for (int k = 0; k < n; k++) {
                float x = 800 + w * (order[n - 1][k] - (n - 1) / 2f);
                double fire = k * 4 * Math.PI / n, a = live[2] + fire;
                float px = r * (float) Math.sin(a), py = 450 - r * (float) Math.cos(a);
                float pin = py - (float) Math.sqrt(l * l - px * px);
                line(c, x - h - 6, 150, x - h - 6, 370, 9, PINK);
                line(c, x + h + 6, 150, x + h + 6, 370, 9, PINK);
                line(c, x - h - 6, 150, x + h + 6, 150, 9, PINK);
                for (int v = 0; v < 2; v++) {
                    double centre = fire + 2 * Math.PI + (v == 0 ? 1 : -1) * Math.toRadians(110);
                    float vx = x + (v == 0 ? -h / 2 : h / 2), open = 20 * (float) lift(live[3], centre);
                    int color = v == 0 ? BLUE : YELLOW;
                    line(c, vx, 85 + open, vx, 160 + open, 6, color);
                    line(c, vx - h / 3, 160 + open, vx + h / 3, 160 + open, 8, color);
                    double nose = (live[3] - centre) / 2 + Math.PI / 2;
                    dot(c, vx, 68, 15, color);
                    line(c, vx, 68, vx + 22 * (float) Math.cos(nose), 68 + 22 * (float) Math.sin(nose), 14, color);
                }
                p.setStyle(Paint.Style.FILL); p.setColor(Color.WHITE);
                c.drawRoundRect(x - h, pin - 30, x + h, pin + 30, 8, 8, p);
                line(c, x, pin, x + px, py, 16, 0xffdddddd);
                line(c, x, 450, x + px, py, 30, 0xffaaaaaa);
                dot(c, x, 450, 24, 0xffaaaaaa);
                dot(c, x, pin, 8, BG);
                dot(c, x, 450, 7, 0xff555555);
            }
        }

        @Override protected void onDraw(Canvas c) {
            state(live);
            scale = Math.min(getWidth() / 1600f, getHeight() / 900f);
            left = (getWidth() - 1600 * scale) / 2;
            top = (getHeight() - 900 * scale) / 2;
            c.drawColor(BG);
            c.translate(left, top);
            c.scale(scale, scale);
            int n = (int) config[0];
            double cc = n * Math.PI / 4 * config[1] * config[1] * config[2] / 1000;

            panel(c, 0, 0, 400, 90, "ENGINE SIMULATOR");
            text(c, "I" + n + " -- " + Math.round(cc) + " CC", 200, 70, 24, Color.LTGRAY);
            panel(c, 0, 90, 200, 300, "MANIFOLD");
            gauge(c, 100, 200, 70, live[4] / 110, Math.round(live[4]) + " kPa", 2);
            panel(c, 200, 90, 400, 300, "GEAR");
            text(c, gear < 0 ? "N" : String.valueOf(gear + 1), 300, 225, 100, Color.WHITE);
            panel(c, 0, 300, 400, 500, "IGNITION");
            for (int k = 0; k < n; k++) {
                boolean fire = ignition && live[0] > 0 && Math.abs(Math.IEEEremainder(live[3] - k * 4 * Math.PI / n, 4 * Math.PI)) < 0.7;
                dot(c, 200 + 60 * (k - (n - 1) / 2f), 410, 24, fire ? YELLOW : 0xff333333);
            }

            panel(c, 400, 0, 1200, 530, "");
            engine(c);
            panel(c, 400, 530, 1200, 700, "CYLINDER 1 PRESSURE");
            float max = 1000;
            for (int i = 0; i < 128; i++) max = Math.max(max, live[5 + i]);
            for (int i = 1; i < 128; i++)
                line(c, 410 + 6.14f * (i - 1), 690 - 120 * live[4 + i] / max, 410 + 6.14f * i, 690 - 120 * live[5 + i] / max, 3, ORANGE);

            float top10 = (float) Math.ceil(config[4] / 1000) + 1;
            panel(c, 1200, 0, 1600, 260, "ENGINE SPEED");
            gauge(c, 1400, 140, 100, live[0] / (top10 * 1000), Math.round(live[0]) + " RPM", config[4] / (top10 * 1000));
            panel(c, 1200, 260, 1600, 500, "VEHICLE SPEED");
            gauge(c, 1400, 385, 90, live[1] * 3.6f / 260, Math.round(live[1] * 3.6f) + " KM/H", 2);

            String[] names = {"IGN", "START", "GEAR -", "GEAR +", "LOAD"};
            for (int i = 0; i < 5; i++) {
                boolean lit = (i == 0 && ignition) || (i == 1 && starter);
                panel(c, 400 + i * 160, 700, 560 + i * 160, 900, "");
                text(c, names[i], 480 + i * 160, 810, 32, lit ? RED : Color.WHITE);
                if (lit) line(c, 440 + i * 160, 840, 520 + i * 160, 840, 8, RED);
            }
            pedal(c, 0, 400, "CLUTCH", clutch);
            pedal(c, 1200, 1400, "BRAKE", brake);
            pedal(c, 1400, 1600, "THROTTLE", throttle);
            postInvalidateOnAnimation();
        }
        void pedal(Canvas c, float l, float r, String name, float v) {
            p.setStyle(Paint.Style.FILL); p.setColor(0x66ee4445); c.drawRect(l, 900 - 380 * v, r, 900, p);
            panel(c, l, 500, r, 900, name);
            text(c, Math.round(v * 100) + "%", (l + r) / 2, 710, 36, Color.WHITE);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            throttle = clutch = brake = 0;
            starter = false;
            for (int i = 0; i < e.getPointerCount(); i++) {
                boolean lifted = action == MotionEvent.ACTION_CANCEL || (i == e.getActionIndex()
                        && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP));
                if (lifted) continue;
                float x = (e.getX(i) - left) / scale, y = (e.getY(i) - top) / scale;
                float v = Math.max(0, Math.min(1, (870 - y) / 320));
                if (y > 500 && x < 400) clutch = v;
                else if (y > 500 && x >= 1200 && x < 1400) brake = v;
                else if (y > 500 && x >= 1400) throttle = v;
                else if (y >= 700 && x >= 560 && x < 720) starter = true;
            }
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                float x = (e.getX(e.getActionIndex()) - left) / scale, y = (e.getY(e.getActionIndex()) - top) / scale;
                if (y >= 700 && x >= 400 && x < 1200) {
                    int b = (int) ((x - 400) / 160);
                    if (b == 0) ignition = !ignition;
                    if (b == 2) gear = Math.max(-1, gear - 1);
                    if (b == 3) gear = Math.min(4, gear + 1);
                    if (b == 4) startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1);
                }
            }
            send();
            return true;
        }
    }
}
