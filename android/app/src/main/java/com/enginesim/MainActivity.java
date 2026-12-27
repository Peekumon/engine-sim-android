package com.enginesim;

import android.app.Activity;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.*;

public class MainActivity extends Activity {
    static { System.loadLibrary("enginesim"); }
    native void start(short[] impulse);
    native void stop();
    native void controls(boolean ignition, boolean starter, float throttle);
    native int rpm();

    private boolean ignition, starter;
    private float throttle;
    private TextView tach;
    private final Runnable tick = new Runnable() {
        public void run() { tach.setText(rpm() + " RPM"); tach.postDelayed(this, 50); }
    };
    private void send() { controls(ignition, starter, throttle); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(48, 48, 48, 48);
        tach = new TextView(this);
        tach.setTextSize(44);
        tach.setGravity(Gravity.CENTER);
        Switch ign = new Switch(this);
        ign.setText("Ignition");
        ign.setOnCheckedChangeListener((v, on) -> { ignition = on; send(); });
        Button crank = new Button(this);
        crank.setText("Hold to start");
        crank.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            starter = a != MotionEvent.ACTION_UP && a != MotionEvent.ACTION_CANCEL;
            send();
            return false;
        });
        TextView label = new TextView(this);
        label.setText("Throttle");
        SeekBar gas = new SeekBar(this);
        gas.setMax(100);
        gas.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean user) { throttle = p / 100f; send(); }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {}
        });
        for (View v : new View[]{tach, ign, crank, label, gas}) box.addView(v, -1, -2);
        setContentView(box);
    }

    private short[] impulse() {
        try (InputStream in = getAssets().open("ir.wav")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
            ByteBuffer b = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
            int at = 12;
            while (b.getInt(at) != 0x61746164) at += 8 + ((b.getInt(at + 4) + 1) & ~1);  // find "data"
            b.position(at + 8);
            short[] samples = new short[Math.min(b.getInt(at + 4), b.remaining()) / 2];
            b.asShortBuffer().get(samples);
            return samples;
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    @Override protected void onResume() { super.onResume(); start(impulse()); send(); tick.run(); }
    @Override protected void onPause() { tach.removeCallbacks(tick); stop(); super.onPause(); }
}
