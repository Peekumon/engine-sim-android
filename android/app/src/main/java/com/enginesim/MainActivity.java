package com.enginesim;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.graphics.*;
import android.os.Bundle;
import android.view.*;
import android.widget.Toast;
import android.media.SoundPool;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import java.util.regex.*;

public class MainActivity extends Activity {
    static { System.loadLibrary("enginesim"); }
    native String load(String dir, int simHz, int rotors, float[] spec);
    native void start();
    native void stop();
    native void controls(boolean ignition, boolean starter, float throttle, float clutch, float dynoSpeed, int gear, float brake);
    native void state(float[] out);

    boolean dirty = true, ignition, starter, mph;
    float throttle, clutch, brake, shaft, lastCycle;
    boolean dyno;
    float dynoRpm = 3000;
    int layer;
    int gear = -1, page, simHz = 8000;
    String engine = "engines/atg-video-2/01_subaru_ej25_eh.mr", name = "";
    final float[] live = new float[656];
    Dash dash;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        engine = getPreferences(0).getString("mr", engine);
        if (engine.startsWith("2stroke:")) engine = "engines/two-stroke/rx100.2s";
        mph = getPreferences(0).getBoolean("mph", false);
        simHz = getPreferences(0).getInt("hz", simHz);
        try { unpack(); } catch (IOException e) { toast(e.toString()); }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (android.os.Build.VERSION.SDK_INT >= 28)
            getWindow().getAttributes().layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        pool = new SoundPool.Builder().setMaxStreams(16).build();
        for (int i = 0; i < 6; i++)
            try { popIds[i] = pool.load(getAssets().openFd("pop" + i + ".wav"), 1); } catch (IOException e) { toast(e.toString()); }
        dash = new Dash();
        setContentView(new Boot());
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (isFinishing()) return;
            booting = false;
            setContentView(dash);
            if (resumed) run();
        }, 2200);
    }
    void unpack() throws IOException {
        File done = new File(getFilesDir(), "data-v7");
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
    int rotorCount;
    boolean booting = true, resumed, sweeping;
    float rotorRatio = 0.14f, topRpm, topSpeed, zeroTo100;
    boolean view3d;
    long launch;
    SoundPool pool;
    final int[] popIds = new int[6];
    int rotors() { return rotorCount; }

    static float unit(String u) {
        switch (u) {
            case "cm": return 0.01f;
            case "mm": return 0.001f;
            case "inch": return 0.0254f;
            case "lb": return 0.4536f;
            case "lb_ft": return 1.356f;
            default: return 1;
        }
    }
    static float number(String src, String key, float fallback) {
        Matcher m = Pattern.compile("\\b" + key + "\\s*[:(]\\s*([0-9.]+)\\s*(?:\\*\\s*units\\.(\\w+))?").matcher(src);
        if (m.find()) return Float.parseFloat(m.group(1)) * (m.group(2) == null ? 1 : unit(m.group(2)));
        Matcher ref = Pattern.compile("\\b" + key + "\\s*[:(]\\s*([A-Za-z_]\\w*)\\s*[,)\\n]").matcher(src);
        while (ref.find())
            if (!key.endsWith(ref.group(1))) return number(src, "label\\s+" + ref.group(1), fallback);
        return fallback;
    }
    // {cylinders, bore, stroke, rod, redline, chamber cc, flywheel, scale, vehicle x6, clutch Nm, gears, ratio x8, brake N}
    static float[] rotarySpec(int rotors, float cc, float redline, String src) {
        float side = (float) Math.cbrt(4 * cc / Math.PI) * 10, k = Math.min(1, 1.6f * cc / 654);
        float mass = number(src, "label\\s+mass", 1200);
        float[] s = {rotors * 2, side, side, side * 1.7f, redline, cc / 9, number(src, "flywheel_mass", 8), k,
                mass, number(src, "drag_coefficient", 0.3f), 2, number(src, "diff_ratio", 3.4f),
                number(src, "tire_radius", 0.3f), 0.01f * mass * 9.81f, number(src, "max_clutch_torque", 400),
                5, 3.6f, 2.1f, 1.4f, 1, 0.8f, 0, 0, 0, number(src, "max_brake_force", 12000)};
        Matcher g = Pattern.compile("add_gear\\(\\s*([0-9.]+)").matcher(src);
        int count = 0;
        while (count < 8 && g.find()) s[16 + count++] = Float.parseFloat(g.group(1));
        if (count > 0) s[15] = count;
        if (src.contains("cross_sectional_area")) {
            Matcher a = Pattern.compile("cross_sectional_area\\s*:\\s*\\(([0-9.]+)\\s*\\*\\s*units.mm\\)\\s*\\*\\s*\\(([0-9.]+)").matcher(src);
            if (a.find()) s[10] = Float.parseFloat(a.group(1)) * Float.parseFloat(a.group(2)) / 1e6f;
        }
        return s;
    }
    // The script's text plus any files it imports from its own folder
    static String source(File f, Set<String> seen) {
        if (!f.isFile() || !seen.add(f.getPath())) return "";
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            copy(in, bytes);
            String src = bytes.toString("UTF-8").replaceAll("//.*", "");
            StringBuilder all = new StringBuilder(src);
            Matcher m = Pattern.compile("import\\s+\"([^\"]+)\"").matcher(src);
            while (m.find()) all.append('\n').append(source(new File(f.getParentFile(), m.group(1)), seen));
            return all.toString();
        } catch (IOException e) { return ""; }
    }
    // Scripts written for the closed-source rotary nodes: read their specs and run them on our rotor model
    boolean loadRotary() {
        rotorCount = 0;
        if (engine.endsWith(".2s")) {
            String[] parts = load(new File(getFilesDir(), "assets/" + engine).getPath(), simHz, -1, null).split("\n");
            name = parts[0];
            if (parts.length > 1) toast("Sound file missing: " + parts[1]);
            return true;
        }
        if (engine.startsWith("rotary:")) {
            rotorCount = engine.charAt(7) - '0';
            rotorRatio = 0.14f;
            name = load(getFilesDir().getPath(), simHz, rotorCount, rotarySpec(rotorCount, 654, 9000, ""));
            return true;
        }
        String src = source(new File(getFilesDir(), "assets/" + engine), new HashSet<>());
        if (!src.contains("wankel_engine")) return false;
        int count = 0;
        for (Matcher m = Pattern.compile("add_rotor\\s*\\(").matcher(src); m.find(); ) count++;
        rotorCount = Math.max(1, Math.min(4, count));
        rotorRatio = Math.max(0.08f, Math.min(0.18f, number(src, "stroke", 0.03f) / 2 / number(src, "radius", 0.105f)));
        // chamber volume = 3 * sqrt(3) * eccentricity * radius * depth
        float cc = 5.196f * number(src, "stroke", 2 * number(src, "throw", 0.015f)) / 2 * number(src, "radius", 0.105f) * number(src, "depth", 0.08f) * 1e6f;
        load(getFilesDir().getPath(), simHz, rotorCount, rotarySpec(rotorCount, cc, number(src, "redline", 9000), src));
        Matcher m = Pattern.compile("name\\s*:\\s*\"([^\"]*)\"").matcher(src);
        name = m.find() ? m.group(1) : rotorCount + "-ROTOR";
        return true;
    }
    void loadEngine() {
        if (loadRotary()) {
            if (dash != null) for (float[] f : dash.peak) f[0] = f[1] = 0;
            return;
        }
        String call = entry(new File(getFilesDir(), "assets/" + engine));
        if (call == null) { toast("No engine found in " + engine); return; }
        String main = "import \"engine_sim.mr\"\nimport \"themes/default.mr\"\nimport \"" + engine + "\"\n\n" + call + "\n";
        try (OutputStream out = new FileOutputStream(new File(getFilesDir(), "assets/main.mr"))) {
            out.write(main.getBytes("UTF-8"));
        } catch (IOException e) { toast(e.toString()); return; }
        String result = load(getFilesDir().getPath(), simHz, 0, null);
        if (result.startsWith("!")) new AlertDialog.Builder(this).setTitle("Engine failed to load").setMessage(result.substring(1)).show();
        else {
            String[] parts = result.split("\n");
            if (parts.length > 1) toast("Sound file missing: " + parts[1] + ". Import it with MENU.");
            name = parts[0]; if (dash != null) for (float[] f : dash.peak) f[0] = f[1] = 0; }
    }
    static String entry(File f) {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            copy(in, bytes);
            String src = bytes.toString("UTF-8").replaceAll("//.*", "");
            if (Pattern.compile("(?m)^(main|set_engine)\\s*\\(").matcher(src).find()) return "";
            if (Pattern.compile("node\\s+main\\b").matcher(src).find()) return "use_default_theme()\nmain()";
            Matcher m = Pattern.compile("public\\s+node\\s+(\\w+)\\s*\\{\\s*alias\\s+output\\s+__out\\s*:\\s*engine\\s*;").matcher(src);
            String node = null;
            while (m.find()) node = m.group(1);
            return node == null ? null : "use_default_theme()\nset_engine(" + node + "())";
        } catch (IOException e) { return null; }
    }
    void select(String path) {
        stop();
        engine = path;
        getPreferences(0).edit().putString("mr", path).apply();
        ignition = dyno = false;
        gear = -1;
        layer = 0;
        loadEngine();
        send();
        start();
    }
    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (!booting) run();
    }
    void run() {
        if (dirty) { loadEngine(); dirty = false; }
        send();
        start();
    }
    @Override protected void onPause() {
        resumed = false;
        sweeping = dyno = false;
        throttle = clutch = brake = 0;
        starter = false;
        stop();
        super.onPause();
    }
    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }
    // One recorded pop for each cylinder, at its first firing after the ignition comes back on
    void pops() {
        int fired = (int) live[14] | ((int) live[15] << 16);
        if (fired == 0) return;
        int n = Math.max(1, (int) live[6]);
        float cc = live[5] * 1000 / n;
        // the recordings are of a 350: play those untouched; other sizes change pitch and loudness
        boolean same = cc >= 325 && cc <= 375;
        float rate = same ? 1 : (float) Math.max(0.5, Math.min(2, Math.cbrt(350 / Math.max(20, cc))));
        float volume = same ? 1 : (float) Math.max(0.3, Math.min(1, Math.sqrt(cc / 350)));
        for (int i = 0; i < n && i < 32; i++)
            if ((fired >>> i & 1) != 0 && (rotors() == 0 || i % 2 == 0))
                pool.play(popIds[(int) (Math.random() * 6)], volume, volume, 1, 0, rate);
    }
    void toggleDyno() {
        if (sweeping) { stopDyno(); return; }
        if (!ignition || live[0] < 500) { toast("Start the engine first, then tap DYNO"); return; }
        for (float[] f : dash.curve) Arrays.fill(f, 0);
        sweeping = dyno = true;
        gear = -1;
        dynoRpm = 1500;
    }
    void stopDyno() { sweeping = dyno = false; throttle = 0; send(); }
    void send() { controls(ignition, starter, throttle, clutch, dyno ? dynoRpm : 0, gear, brake); }

    void find(File dir, String prefix, List<String> found) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) find(f, prefix + f.getName() + "/", found);
            else if (f.getName().endsWith(".2s") || f.getName().endsWith(".mr") && entry(f) != null) found.add(prefix + f.getName());
        }
    }
    void menu() {
        String[] items = {"Choose engine", "Import engine / sound files", mph ? "Use km/h" : "Use mph", "Simulation rate: " + simHz + " Hz",
                "3D view (experimental): " + (view3d ? "ON" : "OFF"), "Reset records"};
        new AlertDialog.Builder(this).setTitle("Options").setItems(items, (d, i) -> {
            if (i == 0) {
                List<String> found = new ArrayList<>();
                find(new File(getFilesDir(), "assets/engines"), "engines/", found);
                Collections.sort(found);
                Collections.addAll(found, "rotary:2", "rotary:3", "rotary:4");
                String[] list = found.toArray(new String[0]);
                String[] labels = new String[list.length];
                for (int n = 0; n < list.length; n++)
                    labels[n] = list[n].replaceAll("^engines/", "").replaceAll("\\.(mr|2s)$", "").replaceAll("^rotary:(\\d)", "$1-rotor rotary").replace('_', ' ');
                new AlertDialog.Builder(this).setTitle("Choose engine").setItems(labels, (x, k) -> { sweeping = dyno = false; select(list[k]); }).show();
            } else if (i == 1) {
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1);
            } else if (i == 2) {
                mph = !mph;
                getPreferences(0).edit().putBoolean("mph", mph).apply();
            } else if (i == 3) {
                int[] rates = {4000, 6000, 8000, 10000, 12000, 16000, 20000, 30000, 40000};
                String[] labels = new String[rates.length];
                for (int r = 0; r < rates.length; r++) labels[r] = rates[r] + " Hz" + (rates[r] > 12000 ? " (experimental, may stutter)" : "");
                new AlertDialog.Builder(this).setItems(labels, (x, r) -> {
                    simHz = rates[r];
                    getPreferences(0).edit().putInt("hz", simHz).apply();
                    select(engine);
                }).show();
            } else if (i == 4) view3d = !view3d;
            else { topRpm = topSpeed = zeroTo100 = 0; for (float[] f : dash.curve) Arrays.fill(f, 0); }
        }).show();
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (result != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip == null) uris.add(data.getData());
        else for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
        File dir = new File(getFilesDir(), "assets/engines/imported");
        dir.mkdirs();
        String chosen = null;
        boolean added = false;
        for (Uri uri : uris) {
            String file = "custom.mr";
            try (Cursor q = getContentResolver().query(uri, null, null, null, null)) {
                if (q != null && q.moveToFirst()) file = q.getString(q.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME));
            }
            file = file.replaceAll("[\\\\/\"]", "_"); // keep the name scripts refer to
            boolean sound = file.toLowerCase(Locale.ROOT).endsWith(".wav");
            if (!sound && !file.endsWith(".mr") && !file.endsWith(".2s")) { toast(file + " is not a .mr or .wav file (unzip archives first)"); continue; }
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                copy(in, bytes);
                byte[] all = bytes.toByteArray();
                int skip = all.length > 2 && all[0] == (byte) 0xEF && all[1] == (byte) 0xBB && all[2] == (byte) 0xBF ? 3 : 0;
                File target = new File(dir, file);
                try (OutputStream out = new FileOutputStream(target)) { out.write(all, skip, all.length - skip); }
                if (sound) added = true;
                else if (file.endsWith(".2s") || entry(target) != null) chosen = "engines/imported/" + file;
            } catch (IOException e) { toast(e.toString()); }
        }
        if (chosen == null && added) chosen = engine; // reload so the new sound is used
        if (chosen == null) return;
        engine = chosen;
        getPreferences(0).edit().putString("mr", engine).apply();
        dirty = true;
        ignition = dyno = false;
        gear = -1;
        layer = 0;
    }

    /** Start-up screen in the style of the original: thin framed panels on near-black, then the logo. */
    class Boot extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final Bitmap logo = BitmapFactory.decodeResource(getResources(), R.drawable.boot_logo);
        final long begun = System.currentTimeMillis();
        Boot() {
            super(MainActivity.this);
            try { p.setTypeface(Typeface.createFromAsset(getAssets(), "GNF.ttf")); } catch (RuntimeException optional) {}
        }
        @Override protected void onDraw(Canvas c) {
            float k = getHeight() / 900f, w = getWidth() / k, done = Math.min(1, (System.currentTimeMillis() - begun) / 2000f);
            c.drawColor(0xff171d27);
            c.scale(k, k);
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2); p.setColor(0xff8a8d92);
            c.drawRect(30, 30, w - 30, 870, p);
            c.drawLine(30, 700, w - 30, 700, p);
            p.setStyle(Paint.Style.FILL); p.setAlpha(255);
            c.drawBitmap(logo, null, new RectF(w / 2 - 380, -10, w / 2 + 380, 750), p);
            p.setColor(Color.WHITE); p.setTextSize(30); p.setTextAlign(Paint.Align.LEFT);
            c.drawText("GITHUB.COM/PEEKUMON", 60, 755, p);
            p.setTextAlign(Paint.Align.RIGHT);
            c.drawText("BASED ON ENGINE-SIM BY ANGETHEGREAT", w - 60, 755, p);
            p.setColor(0xff2a2f38); c.drawRect(60, 800, w - 60, 826, p);
            p.setColor(0xffee4445); c.drawRect(60, 800, 60 + (w - 120) * done, 826, p);
            if (done < 1) postInvalidateOnAnimation();
        }
    }

    /** The desktop app's panel grid, 1600 x 900, centred. */
    class Dash extends View {
        static final int BG = 0xff0e1012, PINK = 0xfff394be, BLUE = 0xff77cee0, YELLOW = 0xfffdbd2e, RED = 0xffee4445, ORANGE = 0xfff4802a;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float scale = 1, left, top;
        final float[][] history = new float[3][160];
        final float[][] peak = new float[32][2], peakAt = new float[32][2];
        Dash() { super(MainActivity.this);
            Typeface face = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
            try { face = Typeface.createFromAsset(getAssets(), "GNF.ttf"); } catch (RuntimeException optional) {}
            p.setTypeface(face);
            loadParts();
        }

        Paint fill(int color) { p.setStyle(Paint.Style.FILL); p.setColor(color); return p; }
        void text(Canvas c, String s, float x, float y, float size, int color) {
            fill(color).setTextSize(size); p.setTextAlign(Paint.Align.CENTER);
            p.setTextScaleX(1);
            if (p.measureText(s) > 390) p.setTextScaleX(390 / p.measureText(s));
            c.drawText(s, x, y, p);
        }
        void line(Canvas c, float x, float y, float x2, float y2, float w, int color) {
            fill(color).setStrokeWidth(w); c.drawLine(x, y, x2, y2, p);
        }
        void panel(Canvas c, float l, float t, float w, float h, String title) {
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2); p.setColor(0xff8a8d92); c.drawRect(l, t, l + w, t + h, p);
            text(c, title, l + w / 2, t + 24, 18, Color.WHITE);
        }
        void gauge(Canvas c, float l, float t, float w, float h, String title, float value, float min, float max, String unit, float red) {
            panel(c, l, t, w, h, title);
            float r = Math.min(w, h - 30) * 0.42f, x = l + w / 2, y = t + 30 + r;
            for (int i = 0; i <= 40; i++) {
                double a = Math.toRadians(135 + 6.75 * i);
                float cs = (float) Math.cos(a), sn = (float) Math.sin(a), in = r - (i % 5 == 0 ? 12 : 6);
                line(c, x + in * cs, y + in * sn, x + r * cs, y + r * sn, 2, i / 40f >= red ? RED : Color.WHITE);
            }
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4);
            float o = r + 6;
            if (red <= 1) {
                p.setColor(ORANGE); c.drawArc(x - o, y - o, x + o, y + o, 135 + 270 * red * 0.85f, 270 * red * 0.15f, false, p);
                p.setColor(RED); c.drawArc(x - o, y - o, x + o, y + o, 135 + 270 * red, 270 * (1 - red), false, p);
            }
            double a = Math.toRadians(135 + 270 * Math.max(0, Math.min(1, (value - min) / (max - min))));
            line(c, x, y, x + (r - 14) * (float) Math.cos(a), y + (r - 14) * (float) Math.sin(a), 5, RED);
            text(c, (Math.abs(value) < 20 ? String.format("%.1f", value) : String.valueOf(Math.round(value))) + unit, x, y + r * 0.95f, Math.max(18, r * 0.27f), Color.WHITE);
        }
        void scope(Canvas c, float l, float t, float w, float h, String title, float[] data, int color) {
            panel(c, l, t, w, h, title);
            float max = 1;
            for (float v : data) max = Math.max(max, v);
            for (int i = 1; i < data.length; i++)
                line(c, l + 4 + (w - 8) * (i - 1) / data.length, t + h - 6 - (h - 40) * data[i - 1] / max,
                        l + 4 + (w - 8) * i / data.length, t + h - 6 - (h - 40) * data[i] / max, 2, color);
        }
        int shade(int color, float k) {
            return Color.rgb((int) (Color.red(color) * k), (int) (Color.green(color) * k), (int) (Color.blue(color) * k));
        }

        final Map<String, Bitmap> parts = new HashMap<>();
        final Map<String, RectF> bounds = new HashMap<>();
        void loadParts() {
            for (String id : new String[]{"Crankshaft", "ConnectingRod", "CylinderHead", "Valve"}) {
                try (InputStream image = getAssets().open("part_" + id + ".png"); InputStream box = getAssets().open("part_" + id + ".txt")) {
                    parts.put(id, BitmapFactory.decodeStream(image));
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    copy(box, bytes);
                    String[] v = bytes.toString("UTF-8").trim().split(" ");
                    bounds.put(id, new RectF(Float.parseFloat(v[0]), Float.parseFloat(v[1]), Float.parseFloat(v[2]), Float.parseFloat(v[3])));
                } catch (IOException e) { toast(e.toString()); }
            }
        }
        // flat crown, arched skirt and two ring grooves, as the desktop app shows it
        void piston(Canvas c, float x, float pin, float h, int color) {
            Path body = new Path();
            float top = pin - h * 0.72f, foot = pin + h * 0.72f;
            body.moveTo(x - h, top); body.lineTo(x + h, top); body.lineTo(x + h, foot); body.lineTo(x + h * 0.76f, foot);
            body.cubicTo(x + h * 0.68f, pin + h * 0.1f, x - h * 0.68f, pin + h * 0.1f, x - h * 0.76f, foot);
            body.lineTo(x - h, foot); body.close();
            c.drawPath(body, fill(color));
            for (int g = 1; g <= 2; g++) {
                line(c, x - h, top + h * 0.13f * g, x - h * 0.86f, top + h * 0.13f * g, h * 0.05f, BG);
                line(c, x + h * 0.86f, top + h * 0.13f * g, x + h, top + h * 0.13f * g, h * 0.05f, BG);
            }
        }
        // origin (x, y) on screen, one mesh unit = unit pixels, turned clockwise by degrees
        void part(Canvas c, String id, float x, float y, float unit, float degrees, int color) {
            Bitmap image = parts.get(id);
            if (image == null) return;
            RectF box = bounds.get(id);
            c.save();
            c.translate(x, y);
            c.rotate(degrees);
            p.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
            fill(Color.WHITE);
            c.drawBitmap(image, null, new RectF(box.left * unit, -box.bottom * unit, box.right * unit, -box.top * unit), p);
            p.setColorFilter(null);
            c.restore();
        }
        void stroke(Canvas c, Path path, int color) {
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3); p.setColor(color); c.drawPath(path, p);
        }

        // Cross-section in real engine coordinates, so inline, V, boxer and radial layouts all come out right
        void engine(Canvas c, int n) {
            float minX = -0.05f, maxX = 0.05f, minY = -0.06f, maxY = 0.06f;
            int layers = 1;
            for (int i = 0; i < n; i++) {
                int at = 16 + 12 * i;
                float a = live[at], reach = live[at + 10] + live[at + 9] * 1.25f, side = live[at + 9] * 0.9f;
                for (int e = -1; e <= 1; e += 2) {
                    float x = -(float) Math.sin(a) * reach + e * side * (float) Math.cos(a);
                    float y = (float) Math.cos(a) * reach + e * side * (float) Math.sin(a);
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x); minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                }
                layers = Math.max(layers, (int) live[at + 11] + 1);
            }
            float s = Math.min(720 / (maxX - minX), 500 / (maxY - minY));
            float cx = 800 - (minX + maxX) / 2 * s, cy = 270 + (minY + maxY) / 2 * s;
            // back layers first and darker; the selected layer is drawn last
            for (int d = layers - 1; d >= 0; d--) {
                int which = (layer + d) % layers;
                float k = d == 0 ? 1 : 0.35f;
                for (int i = 0; i < n; i++) {
                    int at = 16 + 12 * i;
                    if ((int) live[at + 11] != which) continue;
                    float bore = live[at + 9] * s, deck = live[at + 10] * s, pos = live[at + 1] * s, h = bore / 2;
                    float jx = cx + live[at + 2] * s, jy = cy - live[at + 3] * s, mx = cx + live[at + 4] * s, my = cy - live[at + 5] * s;
                    float throwR = (float) Math.hypot(mx - cx, my - cy);
                    part(c, "Crankshaft", cx, cy, throwR, (float) Math.toDegrees(Math.atan2(my - cy, mx - cx)), shade(0xffb3b3b3, k));
                    float a = live[at], degrees = (float) -Math.toDegrees(a);
                    float px = cx - (float) Math.sin(a) * pos, py = cy - (float) Math.cos(a) * pos;
                    // connecting rod: the original's big-end mesh plus its straight shank
                    float lean = (float) Math.toDegrees(Math.atan2(px - jx, jy - py));
                    line(c, jx, jy, px, py, throwR * 0.5f, shade(0xffeeeeee, k));
                    part(c, "ConnectingRod", jx, jy, throwR, lean, shade(0xffeeeeee, k));
                    c.save();
                    c.rotate(degrees, cx, cy);
                    float crown = cy - deck, pin = cy - pos;
                    line(c, cx - h - bore * 0.05f, crown, cx - h - bore * 0.05f, cy - deck * 0.5f, bore * 0.09f, shade(PINK, k));
                    line(c, cx + h + bore * 0.05f, crown, cx + h + bore * 0.05f, cy - deck * 0.5f, bore * 0.09f, shade(PINK, k));
                    piston(c, cx, pin, h, shade(Color.WHITE, k));
                    fill(BG); c.drawCircle(cx, pin, bore * 0.08f, p);
                    if (live[at + 8] > 2000) { fill(0x99fdbd2e); c.drawRect(cx - h, crown, cx + h, pin - h * 0.72f, p); }
                    for (int v = 0; v < 2; v++) {
                        int side = v == 0 ? -1 : 1, color = shade(v == 0 ? BLUE : YELLOW, k);
                        float lift = live[at + 6 + v] * 0.001f * s * 1.6f, vx = cx + side * h * 0.45f, tip = crown - h * 1.99f;
                        if (live[at + 6 + v] > peak[i][v]) { peak[i][v] = live[at + 6 + v]; peakAt[i][v] = live[13]; }
                        if (v == 0) part(c, "CylinderHead", cx, crown, h, 0, shade(PINK, k));
                        part(c, "Valve", vx, crown + lift, h, 0, color);
                        float camY = tip - bore * 0.17f;
                        fill(color); c.drawCircle(vx, camY, bore * 0.15f, p);
                        double turnCam = Math.PI / 2 + (live[13] - peakAt[i][v]) / 2;
                        p.setStrokeCap(Paint.Cap.ROUND);
                        line(c, vx, camY, vx + bore * 0.2f * (float) Math.cos(turnCam), camY + bore * 0.2f * (float) Math.sin(turnCam), bore * 0.14f, color);
                        p.setStrokeCap(Paint.Cap.BUTT);
                    }
                    c.restore();
                    fill(shade(0xff666666, k)); c.drawCircle(cx, cy, h * 0.14f, p);
                }
            }
            if (layers > 1) text(c, "LAYER " + (layer % layers + 1) + "/" + layers + " (TAP)", 800, 520, 18, Color.LTGRAY);
        }

        // Piston-ported two-stroke: the piston uncovers the ports, the crankcase pumps, the chamber pipe tunes
        void box(Canvas c, float l, float t, float r, float b, float round, int color) {
            c.drawRoundRect(new RectF(l, t, r, b), round, round, fill(color));
        }
        void twoStroke(Canvas c) {
            float bore = live[32], stroke = live[36], rod = live[35];
            if (bore <= 0) return;
            float cx = 515, cy = 887, s = Math.min(232 / bore, 557 / (rod + stroke / 2)), h = bore / 2 * s, reach = stroke / 2 * s;
            float pin = cy - live[17] * s, jx = cx + live[18] * s, jy = cy - live[19] * s;
            float tdc = cy - (stroke / 2 + rod) * s - 0.72f * h;        // piston crown at the top of its travel
            float ex = tdc + live[33] * s, tr = tdc + live[34] * s, bdc = tdc + stroke * s;
            float head = tdc - 24, in = cx - h, out = cx + h, foot = bdc + 224;
            c.save();
            c.translate(800, 0);
            c.scale(0.54f, 0.54f);
            c.translate(-cx, -90);
            box(c, in - 42, head - 79, out + 42, head + 96, 40, PINK);   // head
            box(c, in, head, out, head + 96, 0, BG);
            box(c, in + 26, head - 25, out - 26, head + 12, 13, BG);
            if (live[24] > 2000) box(c, in, head, out, pin - 0.72f * h, 0, 0xccf4802a);
            box(c, in - 42, head + 36, in, tr, 0, PINK);                 // left wall, transfer port below
            box(c, in - 42, bdc, in, foot, 5, PINK);
            box(c, out, head + 36, out + 41, ex, 0, PINK);               // right wall, exhaust port below
            box(c, out, bdc, out + 41, foot, 5, PINK);
            box(c, cx - 18, head - 79, cx + 18, head - 20, 5, 0xffe6e6e6);
            part(c, "Crankshaft", cx, cy, reach, (float) Math.toDegrees(Math.atan2(jy - cy, jx - cx)), 0xffb3b3b3);
            float k = 0.65f * reach / (float) Math.hypot(cx - jx, pin - jy);
            line(c, jx + (cx - jx) * k, jy + (pin - jy) * k, cx, pin, 56, 0xffeeeeee);
            part(c, "ConnectingRod", jx, jy, reach, (float) Math.toDegrees(Math.atan2(cx - jx, jy - pin)), 0xffeeeeee);
            fill(0xffb3b3b3); c.drawCircle(jx, jy, 58, p);
            fill(0xffeeeeee); c.drawCircle(jx, jy, 27, p);
            piston(c, cx, pin, h, Color.WHITE);
            fill(BG); c.drawCircle(cx, pin, 19, p);
            c.restore();
        }

        // True Wankel geometry: epitrochoid housing, triangular rotor turning at a third of shaft speed
        void rotary(Canvas c, int count) {
            float step = (float) ((live[13] - lastCycle + 4 * Math.PI) % (4 * Math.PI));
            lastCycle = live[13];
            if (live[0] > 0) shaft = (float) ((shaft + step) % (6 * Math.PI));
            int which = layer % count;
            float R = 190, E = R * rotorRatio, bulge = Math.max(0.5f, 2 - 8 * rotorRatio);
            c.save();
            c.translate(800, 265);
            c.rotate(90);
            Path housing = new Path();
            for (int i = 0; i <= 120; i++) {
                double t = i * Math.PI / 60;
                float x = (float) (E * Math.cos(3 * t) + R * Math.cos(t)), y = (float) (E * Math.sin(3 * t) + R * Math.sin(t));
                if (i == 0) housing.moveTo(x, y); else housing.lineTo(x, y);
            }
            boolean firing = live[24 + 24 * which] > 2000 || live[36 + 24 * which] > 2000;
            c.drawPath(housing, fill(firing ? ORANGE : 0xff303234));
            float cx = E * (float) Math.cos(shaft), cy = E * (float) Math.sin(shaft);
            float[] vx = new float[3], vy = new float[3];
            for (int k = 0; k < 3; k++) {
                double t = shaft / 3 + k * 2 * Math.PI / 3;
                vx[k] = cx + R * (float) Math.cos(t); vy[k] = cy + R * (float) Math.sin(t);
            }
            Path rotor = new Path();
            rotor.moveTo(vx[0], vy[0]);
            for (int k = 0; k < 3; k++) {
                int m = (k + 1) % 3;
                float mx = (vx[k] + vx[m]) / 2, my = (vy[k] + vy[m]) / 2;
                rotor.quadTo(mx + (mx - cx) * bulge, my + (my - cy) * bulge, vx[m], vy[m]);
            }
            for (int other = count - 1; other > 0; other--) {
                c.save();
                c.rotate(other * 360f / count, 0, 0);
                c.drawPath(rotor, fill(0x33ffffff));
                c.restore();
            }
            c.drawPath(rotor, fill(Color.WHITE));
            for (int k = 0; k < 3; k++) { fill(0xff777777); c.drawCircle(vx[k], vy[k], 7, p); }
            fill(0xffbbbbbb); c.drawCircle(cx, cy, 3 * E, p);
            fill(BG); c.drawCircle(cx, cy, 2.5f * E, p);
            fill(0xff999999); c.drawCircle(0, 0, 2 * E, p);
            fill(0xff666666); c.drawCircle(cx, cy, E * 0.8f, p);
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(12); p.setColor(0xffbbbbbb); c.drawPath(housing, p);
            c.restore();
            text(c, "ROTOR " + (which + 1) + "/" + count + " (TAP)", 800, 520, 18, Color.LTGRAY);
        }

        final float[][] curve = new float[2][100];
        final float[][] pv = new float[2][120];

        // Extra panels in the space beside the 16:9 dashboard on wide phones
        void sides(Canvas c, float m, int n) {
            float rpm = live[0], kmh = live[1] * 3.6f;
            topRpm = Math.max(topRpm, rpm); topSpeed = Math.max(topSpeed, kmh);
            if (kmh < 1) launch = 0; else if (launch == 0) launch = System.currentTimeMillis();
            if (kmh >= 100 && zeroTo100 == 0 && launch > 0) zeroTo100 = (System.currentTimeMillis() - launch) / 1000f;
            int bin = Math.min(99, (int) (rpm / 150));
            dynoGraph(c, -m, 0, m, 450);
            panel(c, -m, 450, m, 450, "PRESSURE / VOLUME");
            float lo = 9e9f, hi = -9e9f, top = 1000;
            for (int i = 0; i < 128; i++) { lo = Math.min(lo, live[400 + i]); hi = Math.max(hi, live[400 + i]); top = Math.max(top, live[528 + i]); }
            Path loop = new Path();
            for (int i = 0; i <= 128; i++) {
                // larger chamber volume (piston lower) to the right
                float px = -m + 10 + (m - 20) * (hi - live[400 + i % 128]) / Math.max(1e-5f, hi - lo), py = 890 - 390 * live[528 + i % 128] / top;
                if (i == 0) loop.moveTo(px, py); else loop.lineTo(px, py);
            }
            stroke(c, loop, BLUE);
            panel(c, 1600, 0, m, 450, "RECORDS");
            String[] rows = {"PEAK RPM", String.valueOf(Math.round(topRpm)), "TOP SPEED", Math.round(topSpeed * (mph ? 0.6214f : 1)) + (mph ? " MPH" : " KM/H"),
                    "0-100 KM/H", zeroTo100 > 0 ? String.format("%.1f S", zeroTo100) : "--"};
            for (int i = 0; i < 6; i++) text(c, rows[i], 1600 + m / 2, 90 + i * 55, i % 2 == 0 ? 20 : 34, i % 2 == 0 ? Color.LTGRAY : Color.WHITE);
            panel(c, 1600, 450, m, 450, "SHIFT LIGHT");
            float frac = rpm / Math.max(1000, live[4]);
            for (int i = 0; i < 8; i++) {
                fill(frac > 0.5f + i * 0.0625f ? (i < 4 ? BLUE : i < 6 ? YELLOW : RED) : 0xff25272a);
                c.drawRect(1620, 840 - i * 48, 1580 + m, 878 - i * 48, p);
            }
        }

        void dynoGraph(Canvas c, float l, float t, float w, float h) {
            panel(c, l, t, w, h, "DYNO CURVE");
            float max = 5;
            for (int i = 0; i < 100; i++) max = Math.max(max, Math.max(curve[0][i], curve[1][i]));
            for (int k = 0; k < 2; k++) {
                Path line = new Path();
                boolean started = false;
                for (int i = 0; i < 100; i++) {
                    if (curve[k][i] <= 0) continue;
                    float px = l + 8 + (w - 16) * i * 150 / Math.max(3000, live[4]), py = t + h - 8 - (h - 70) * curve[k][i] / max;
                    if (started) line.lineTo(px, py); else line.moveTo(px, py);
                    started = true;
                }
                stroke(c, line, k == 0 ? ORANGE : PINK);
            }
            text(c, max > 5 ? String.format("%.1f LB-FT / HP MAX", max) : "TAP DYNO", l + w / 2, t + 48, 15, Color.LTGRAY);
        }

        @Override protected void onDraw(Canvas c) {
            state(live);
            scale = Math.min(getWidth() / 1600f, getHeight() / 900f);
            left = (getWidth() - 1600 * scale) / 2;
            top = (getHeight() - 900 * scale) / 2;
            c.drawColor(BG);
            c.translate(left, top);
            c.scale(scale, scale);
            pops();
            if (sweeping) {
                throttle = 1;
                gear = -1;
                dynoRpm += 12;                                  // about 700 rpm each second
                if (dynoRpm >= live[4] - 200 || !ignition) stopDyno(); else send();
            }
            int n = (int) live[6];
            gear = Math.min(gear, 7);
            float rpm = live[0], red = Math.max(1000, live[4]), top10 = (float) Math.ceil(red / 1000 + 1) * 1000;
            float theory = live[5] * rpm / 120 / 24.47f / 0.001195f;
            panel(c, 0, 0, 400, 90, name);
            text(c, rotors() > 0 ? String.format("%d CC  %d ROTOR", Math.round(live[5] * 500), rotors()) : n + " CYL -- " + String.format("%.2f L", live[5]), 200, 66, 22, Color.LTGRAY);
            gauge(c, 0, 90, 133, 170, "TORQUE", live[7], 0, 800, "", 2);
            gauge(c, 133, 90, 133, 170, "HP", live[8], 0, 800, "", 2);
            gauge(c, 266, 90, 134, 170, "AIR SCFM", live[12], 0, 1200, "", 2);
            gauge(c, 0, 260, 133, 170, "IN. AFR", live[9], 0, 50, "", 2);
            gauge(c, 133, 260, 133, 170, "EX. O2", live[10], 0, 21, "%", 2);
            gauge(c, 266, 260, 134, 170, "VOL. EFF", theory > 1 ? 100 * live[12] / theory : 0, 0, 150, "%", 0.85f);
            panel(c, 0, 430, 133, 130, "GEAR");
            text(c, live[2] < 0 ? "N" : String.valueOf((int) live[2] + 1), 66, 525, 70, Color.WHITE);
            panel(c, 133, 430, 133, 130, "FUEL");
            text(c, String.format("%.3f L", live[11]), 200, 500, 22, Color.WHITE);
            text(c, String.format("%.3f GAL", live[11] / 3.785f), 200, 530, 16, Color.LTGRAY);
            panel(c, 266, 430, 134, 130, "IGNITION");
            for (int k = 0; k < n; k++) {
                fill(live[24 + 12 * k] > 2000 ? ORANGE : 0xff25272a);
                float bx = 272 + 31 * (k % 4), by = 462 + (n > 16 ? 12 : 24) * (k / 4);
                c.drawRect(bx, by, bx + 27, by + (n > 16 ? 10 : 20), p);
            }

            panel(c, 400, 0, 800, 530, "");
            if (engine.endsWith(".2s")) { gear = Math.min(gear, Math.max(1, (int) live[30]) - 1); twoStroke(c); }
            else if (rotors() > 0) rotary(c, rotors());
            else if (view3d) {
                // extruded view: every cylinder layer stepped back into the screen
                int front = layer;
                for (int d = 5; d >= 0; d--) { c.save(); c.translate(d * 9, -d * 5); layer = front + (d > 2 ? 1 : 0); engine(c, n); c.restore(); }
                layer = front;
            } else engine(c, n);
            float margin = left / scale;
            if (margin > 130) sides(c, margin, n);
            for (int i = 0; i < 3; i++) System.arraycopy(history[i], 1, history[i], 0, history[i].length - 1);
            history[0][159] = live[24];
            history[1][159] = Math.max(live[22], live[23]);
            if (sweeping && live[7] > 0 && dynoRpm > 1900) {     // skip the first moments while the dyno settles
                int bin = Math.min(99, (int) (rpm / 150));
                curve[0][bin] = live[7];
                curve[1][bin] = live[8];
            }
            scope(c, 400, 530, 267, 170, "CYL 1 PRESSURE", history[0], ORANGE);
            scope(c, 667, 530, 266, 170, "VALVE LIFT", history[1], BLUE);
            dynoGraph(c, 933, 530, 267, 170);

            gauge(c, 1200, 0, 200, 250, "ENGINE SPEED", rpm, 0, top10, " rpm", red / top10);
            gauge(c, 1400, 0, 200, 250, "VEHICLE SPEED", live[1] * (mph ? 2.237f : 3.6f), 0, mph ? 220 : 350, mph ? " mph" : " km/h", 2);
            gauge(c, 1200, 250, 200, 230, "MANIFOLD", (live[3] - 101.325f) * 0.2953f, -30, 5, " inHg", 0.9f);
            panel(c, 1400, 250, 200, 230, "THROTTLE PLATE");
            line(c, 1450, 300, 1450, 450, 4, Color.WHITE);
            line(c, 1550, 300, 1550, 450, 4, Color.WHITE);
            c.save(); c.rotate(-80 * throttle, 1500, 375); line(c, 1455, 375, 1545, 375, 4, Color.WHITE); c.restore();

            String[] names = {"IGN", "START", "DYNO", "GEAR -", "GEAR +", "MENU"};
            for (int i = 0; i < 6; i++) {
                boolean lit = (i == 0 && ignition) || (i == 1 && starter) || (i == 2 && dyno);
                panel(c, 400 + i * 800 / 6f, 700, 800 / 6f, 200, "");
                text(c, names[i], 400 + (i + 0.5f) * 800 / 6, 810, 28, lit ? RED : Color.WHITE);
            }
            pedal(c, 0, 560, 200, "CLUTCH", clutch, Math.round(clutch * 100) + "%");
            pedal(c, 200, 560, 200, "BRAKE", brake, Math.round(brake * 100) + "%");
            pedal(c, 1200, 480, 200, "DYNO SPEED", dynoRpm / 10000, Math.round(dynoRpm) + " rpm" + (dyno ? "" : " (off)"));
            pedal(c, 1400, 480, 200, "THROTTLE", throttle, Math.round(throttle * 100) + "%");
            postInvalidateOnAnimation();
        }
        void pedal(Canvas c, float l, float t, float w, String title, float v, String label) {
            fill(0x66ee4445); c.drawRect(l, 900 - (870 - t) * v, l + w, 900, p);
            panel(c, l, t, w, 900 - t, title);
            text(c, label, l + w / 2, (t + 900) / 2, 26, Color.WHITE);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            throttle = clutch = brake = 0;
            starter = false;
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (action == MotionEvent.ACTION_CANCEL || (i == e.getActionIndex()
                        && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP))) continue;
                float x = (e.getX(i) - left) / scale, y = (e.getY(i) - top) / scale;
                if (x >= 0 && x < 200 && y > 560) clutch = Math.max(0, Math.min(1, (870 - y) / 260));
                else if (x >= 200 && x < 400 && y > 560) brake = Math.max(0, Math.min(1, (870 - y) / 260));
                else if (x >= 1400 && x < 1600 && y > 480) throttle = Math.max(0, Math.min(1, (870 - y) / 340));
                else if (x >= 1200 && x < 1400 && y > 480) { }   // the dyno sets its own speed
                else if (y >= 700 && x >= 533 && x < 667) starter = true;
            }
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                float x = (e.getX(e.getActionIndex()) - left) / scale, y = (e.getY(e.getActionIndex()) - top) / scale;
                if (y >= 700 && x >= 400 && x < 1200) {
                    int b = (int) ((x - 400) * 6 / 800);
                    if (b == 0) ignition = !ignition;
                    if (b == 2) toggleDyno();
                    if (b == 3) gear = Math.max(-1, gear - 1);
                    if (b == 4) gear = Math.min(7, gear + 1);
                    if (b == 5) menu();
                } else if (x >= 400 && x < 1200 && y < 530) layer++;
            }
            send();
            return true;
        }
    }
}
