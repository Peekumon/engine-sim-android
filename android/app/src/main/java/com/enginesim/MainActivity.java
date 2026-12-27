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
    final float[] live = new float[3];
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

    /** Whole screen, drawn on a 1600 x 900 virtual canvas. */
    class Dash extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final String[] buttons = {"IGN", "START", "GEAR -", "GEAR +", "LOAD"};
        float scale = 1;
        Dash() { super(MainActivity.this); }

        void text(Canvas c, String s, float x, float y, float size, int color) {
            p.setStyle(Paint.Style.FILL); p.setColor(color); p.setTextSize(size); p.setTextAlign(Paint.Align.CENTER);
            c.drawText(s, x, y, p);
        }
        void box(Canvas c, float l, float t, float r, float b, int color) {
            p.setStyle(Paint.Style.FILL); p.setColor(color); c.drawRect(l, t, r, b, p);
        }
        void line(Canvas c, float x, float y, float x2, float y2, float w, int color) {
            p.setColor(color); p.setStrokeWidth(w); c.drawLine(x, y, x2, y2, p);
        }
        void gauge(Canvas c, float x, float y, float value, float max, String name) {
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4); p.setColor(Color.GRAY);
            c.drawCircle(x, y, 170, p);
            for (int i = 0; i <= 10; i++) {
                double a = Math.toRadians(135 + 27 * i);
                float cs = (float) Math.cos(a), sn = (float) Math.sin(a);
                line(c, x + 145 * cs, y + 145 * sn, x + 168 * cs, y + 168 * sn, 4, i >= 9 ? Color.RED : Color.WHITE);
                text(c, String.valueOf(Math.round(max * i / 10)), x + 115 * cs, y + 115 * sn + 9, 24, Color.LTGRAY);
            }
            double a = Math.toRadians(135 + 270 * Math.min(1, value / max));
            line(c, x, y, x + 140 * (float) Math.cos(a), y + 140 * (float) Math.sin(a), 8, 0xffff8800);
            text(c, Math.round(value) + " " + name, x, y + 130, 32, Color.WHITE);
        }

        @Override protected void onDraw(Canvas c) {
            state(live);
            scale = Math.min(getWidth() / 1600f, getHeight() / 900f);
            c.scale(scale, scale);
            c.drawColor(0xff0e1014);
            gauge(c, 200, 310, live[0], (float) Math.ceil(config[4] / 1000) * 1000 + 1000, "rpm");
            gauge(c, 1400, 310, live[1] * 3.6f, 260, "km/h");

            // Cylinder cross-sections, driven by the crank angle
            int n = (int) config[0];
            int[][] order = {{0}, {0, 1}, {0, 2, 1}, {0, 2, 3, 1}, {0, 1, 3, 4, 2}, {0, 4, 2, 5, 1, 3}};
            float w = 780f / n, half = Math.min(w * 0.35f, 70), r = 70, l = r * 2 * config[3] / config[2];
            for (int k = 0; k < n; k++) {
                float x = 410 + w * (order[n - 1][k] + 0.5f);
                double a = live[2] + k * 4 * Math.PI / n;
                float px = r * (float) Math.sin(a), py = 560 - r * (float) Math.cos(a);
                float pin = 560 - r * (float) Math.cos(a) - (float) Math.sqrt(l * l - px * px);
                line(c, x - half, 90, x - half, 470, 5, Color.GRAY);
                line(c, x + half, 90, x + half, 470, 5, Color.GRAY);
                box(c, x - half + 4, pin - 30, x + half - 4, pin + 25, 0xffb8c0cc);
                line(c, x, pin, x + px, py, 14, 0xff7d8794);
                line(c, x, 560, x + px, py, 20, 0xffff8800);
            }

            text(c, gear < 0 ? "N" : String.valueOf(gear + 1), 800, 80, 70, Color.WHITE);
            for (int i = 0; i < 5; i++) {
                boolean lit = (i == 0 && ignition) || (i == 1 && starter);
                box(c, 410 + i * 158, 700, 558 + i * 158, 860, lit ? 0xff2e7d32 : 0xff2a2f38);
                text(c, buttons[i], 484 + i * 158, 792, 34, Color.WHITE);
            }
            pedal(c, 20, "CLUTCH", clutch);
            pedal(c, 1210, "BRAKE", brake);
            pedal(c, 1400, "GAS", throttle);
            postInvalidateOnAnimation();
        }
        void pedal(Canvas c, float x, String name, float v) {
            box(c, x, 510, x + 180, 880, 0xff2a2f38);
            box(c, x, 880 - 370 * v, x + 180, 880, 0xff1565c0);
            text(c, name, x + 90, 550, 34, Color.WHITE);
        }

        // Pedals follow every finger: higher on the pedal means pressed harder
        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            throttle = clutch = brake = 0;
            starter = false;
            for (int i = 0; i < e.getPointerCount(); i++) {
                boolean lifted = action == MotionEvent.ACTION_CANCEL || (i == e.getActionIndex()
                        && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP));
                if (lifted) continue;
                float x = e.getX(i) / scale, y = e.getY(i) / scale;
                float v = Math.max(0, Math.min(1, (860 - y) / 280));
                if (y > 510 && x < 200) clutch = v;
                else if (y > 510 && x >= 1210 && x < 1390) brake = v;
                else if (y > 510 && x >= 1400) throttle = v;
                else if (x >= 410 && x < 1200 && y >= 700 && (x - 410) / 158 >= 1 && (x - 410) / 158 < 2) starter = true;
            }
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                float x = e.getX(e.getActionIndex()) / scale, y = e.getY(e.getActionIndex()) / scale;
                if (y >= 700 && x >= 410 && x < 1200) {
                    int b = (int) ((x - 410) / 158);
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
