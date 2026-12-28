package com.enginesim;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.*;
import android.os.Bundle;
import android.view.*;
import android.widget.Toast;
import java.io.*;
import java.util.*;
import java.util.zip.*;

public class MainActivity extends Activity {
    static { System.loadLibrary("enginesim"); }
    native String load(String dir, int simHz);
    native void start();
    native void stop();
    native void controls(boolean ignition, boolean starter, float throttle, float clutch, float brake, int gear);
    native void state(float[] out);

    boolean dirty = true, ignition, starter, mph;
    float throttle, clutch, brake;
    int gear = -1, page, simHz = 8000;
    String engine = "engines/atg-video-2/01_subaru_ej25_eh.mr", name = "";
    final float[] live = new float[136];
    Dash dash;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        engine = getPreferences(0).getString("mr", engine);
        mph = getPreferences(0).getBoolean("mph", false);
        simHz = getPreferences(0).getInt("hz", simHz);
        try { unpack(); } catch (IOException e) { toast(e.toString()); }
        dash = new Dash();
        setContentView(dash);
    }
    void unpack() throws IOException {
        File done = new File(getFilesDir(), "data-v1");
        if (done.exists()) return;
        try (ZipInputStream zip = new ZipInputStream(getAssets().open("data.zip"))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (e.isDirectory()) continue;
                File f = new File(getFilesDir(), e.getName());
                f.getParentFile().mkdirs();
                try (OutputStream out = new FileOutputStream(f)) { copy(zip, out); }
            }
        }
        done.createNewFile();
    }
    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] chunk = new byte[8192];
        for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
    }
    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    // The native side compiles assets/main.mr, the same entry point as the desktop app
    void loadEngine() {
        String main = "import \"engine_sim.mr\"\nimport \"themes/default.mr\"\nimport \"" + engine
                + "\"\n\nuse_default_theme()\nmain()\n";
        try (OutputStream out = new FileOutputStream(new File(getFilesDir(), "assets/main.mr"))) {
            out.write(main.getBytes("UTF-8"));
        } catch (IOException e) { toast(e.toString()); return; }
        String result = load(getFilesDir().getPath(), simHz);
        if (result.startsWith("!")) new AlertDialog.Builder(this).setTitle("Engine failed to load").setMessage(result.substring(1)).show();
        else name = result;
    }
    void select(String path) {
        stop();
        engine = path;
        getPreferences(0).edit().putString("mr", path).apply();
        ignition = false;
        gear = -1;
        loadEngine();
        send();
        start();
    }
    @Override protected void onResume() {
        super.onResume();
        if (dirty) { loadEngine(); dirty = false; }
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

    void find(File dir, String prefix, List<String> found) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) find(f, prefix + f.getName() + "/", found);
            else if (f.getName().endsWith(".mr") && !f.getName().equals("radial.mr")) found.add(prefix + f.getName());
        }
    }
    void menu() {
        String[] items = {"Choose engine", "Import .mr engine", mph ? "Use km/h" : "Use mph", "Simulation rate: " + simHz + " Hz"};
        new AlertDialog.Builder(this).setTitle("Options").setItems(items, (d, i) -> {
            if (i == 0) {
                List<String> found = new ArrayList<>();
                find(new File(getFilesDir(), "assets/engines"), "engines/", found);
                Collections.sort(found);
                String[] list = found.toArray(new String[0]);
                new AlertDialog.Builder(this).setItems(list, (x, k) -> select(list[k])).show();
            } else if (i == 1) {
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1);
            } else if (i == 2) {
                mph = !mph;
                getPreferences(0).edit().putBoolean("mph", mph).apply();
            } else {
                simHz = simHz >= 12000 ? 4000 : simHz + 2000;
                getPreferences(0).edit().putInt("hz", simHz).apply();
                select(engine);
            }
        }).show();
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (result != RESULT_OK || data == null) return;
        File file = new File(getFilesDir(), "assets/engines/imported/custom_" + System.currentTimeMillis() + ".mr");
        file.getParentFile().mkdirs();
        try (InputStream in = getContentResolver().openInputStream(data.getData());
             OutputStream out = new FileOutputStream(file)) {
            copy(in, out);
            engine = "engines/imported/" + file.getName();
            getPreferences(0).edit().putString("mr", engine).apply();
            dirty = true;
            ignition = false;
            gear = -1;
        } catch (IOException e) { toast(e.toString()); }
    }

    /** Original-style panel layout on a 1600 x 900 virtual canvas, centred on the screen. */
    class Dash extends View {
        static final int BG = 0xff0e1012, PINK = 0xfff394be, BLUE = 0xff77cee0, YELLOW = 0xfffdbd2e, RED = 0xffee4445, ORANGE = 0xfff4802a;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float scale = 1, left, top;
        final float[] trace = new float[200];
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
        // One slot per cylinder, tilted to its bank angle, from the simulated positions
        void engine(Canvas c) {
            int n = (int) live[6], cols = n > 8 ? (n + 1) / 2 : Math.max(1, n), rows = n > 8 ? 2 : 1;
            for (int i = 0; i < n; i++) {
                int at = 8 + 8 * i;
                float w = 780f / cols, size = Math.min(w * 0.8f, 370f / rows);
                float x = 410 + w * (i % cols + 0.5f), y = 500f / rows * (i / cols + 1) - 40;
                float px = x + size * live[at + 1], py = y - size * live[at + 2];
                float jx = x + size * live[at + 3], jy = y - size * live[at + 4];
                float half = Math.min(size * 0.2f, w * 0.3f);
                line(c, x, y, jx, jy, half * 0.6f, 0xffaaaaaa);
                line(c, jx, jy, px, py, half * 0.35f, 0xffdddddd);
                dot(c, x, y, half * 0.4f, 0xffaaaaaa);
                c.save();
                c.rotate((float) -Math.toDegrees(live[at]), x, y);
                float crown = y - size, along = (float) Math.hypot(px - x, py - y);
                line(c, x - half - 5, crown, x - half - 5, y - size * 0.45f, 5, PINK);
                line(c, x + half + 5, crown, x + half + 5, y - size * 0.45f, 5, PINK);
                line(c, x - half, y - along, x + half, y - along, half * 0.55f, live[at + 7] > 2500 ? YELLOW : Color.WHITE);
                line(c, x - half, crown + live[at + 5], x - 6, crown + live[at + 5], 6, BLUE);
                line(c, x + 6, crown + live[at + 6], x + half, crown + live[at + 6], 6, YELLOW);
                c.restore();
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
            int n = (int) live[6];
            gear = Math.min(gear, 7);
            panel(c, 0, 0, 400, 90, name);
            text(c, n + " CYL -- " + String.format("%.1f L", live[5]), 200, 70, 24, Color.LTGRAY);
            panel(c, 0, 90, 200, 300, "MANIFOLD");
            gauge(c, 100, 200, 70, live[3] / 110, Math.round(live[3]) + " kPa", 2);
            panel(c, 200, 90, 400, 300, "GEAR");
            text(c, live[2] < 0 ? "N" : String.valueOf((int) live[2] + 1), 300, 225, 100, Color.WHITE);
            panel(c, 0, 300, 400, 500, "IGNITION");
            for (int k = 0; k < n && k < 16; k++)
                dot(c, 60 + 40 * (k % 8), 390 + 50 * (k / 8), 16, live[15 + 8 * k] > 2500 ? YELLOW : 0xff333333);
            panel(c, 400, 0, 1200, 530, "");
            if (page == 0) engine(c);
            else for (int k = 0; k < n && k < 16; k++)
                text(c, "CYL " + (k + 1) + "   " + Math.round(live[15 + 8 * k]) + " kPa   IN " + String.format("%.1f", live[13 + 8 * k])
                        + " mm   EX " + String.format("%.1f", live[14 + 8 * k]) + " mm", 800, 45 + 30 * k, 24, Color.WHITE);
            panel(c, 400, 530, 1200, 700, "CYLINDER 1 PRESSURE");
            System.arraycopy(trace, 1, trace, 0, trace.length - 1);
            trace[trace.length - 1] = live[15];
            float max = 1000;
            for (float t : trace) max = Math.max(max, t);
            for (int i = 1; i < trace.length; i++)
                line(c, 410 + 3.9f * (i - 1), 690 - 120 * trace[i - 1] / max, 410 + 3.9f * i, 690 - 120 * trace[i] / max, 3, ORANGE);
            float top10 = (float) Math.ceil(live[4] / 1000) + 1;
            panel(c, 1200, 0, 1600, 260, "ENGINE SPEED");
            gauge(c, 1400, 140, 100, live[0] / (top10 * 1000), Math.round(live[0]) + " RPM", live[4] / (top10 * 1000));
            panel(c, 1200, 260, 1600, 500, "VEHICLE SPEED");
            float speed = live[1] * (mph ? 2.237f : 3.6f);
            gauge(c, 1400, 385, 90, speed / 260, Math.round(speed) + (mph ? " MPH" : " KM/H"), 2);

            String[] names = {"IGN", "START", "GEAR -", "GEAR +", "MENU"};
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
                    if (b == 3) gear = Math.min(7, gear + 1);
                    if (b == 4) menu();
                } else if (x >= 400 && x < 1200 && y < 530) {
                    page = 1 - page;  // tap the engine view to switch pages
                }
            }
            send();
            return true;
        }
    }
}
