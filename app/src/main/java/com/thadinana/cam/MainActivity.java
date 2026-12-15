package com.thadinana.cam;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

public class MainActivity extends Activity {

    private static final int REQ_PERM = 11;
    private static final int[] FPS = {5, 10, 15, 24, 30};
    private static final int[] ROT = {0, 90, 180, 270};

    private static boolean userStopped = false;      // reset when the process restarts
    private SharedPreferences prefs;
    private TextView tvStatus, tvAddr, tvQ;
    private Button btn;
    private Spinner spFps, spRot;
    private SeekBar sbQ;
    private final Handler h = new Handler(Looper.getMainLooper());

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refresh();
            h.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("cam", MODE_PRIVATE);
        StreamService.installCrashRelauncher(this);
        buildUi();
        if (!StreamService.running && !userStopped) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    && (Build.VERSION.SDK_INT >= 29
                    || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED)) {
                startStream();
            } else {
                onToggle();                               // asks for the permissions once
            }
        }
    }

    private TextView label(String t) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextColor(Color.parseColor("#9fe7ff"));
        v.setTextSize(14);
        v.setPadding(0, 24, 0, 6);
        return v;
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor("#07111e"));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(40, 60, 40, 60);
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("ThadiNaNaCam");
        title.setTextColor(Color.WHITE);
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Drone camera: stream + REC + photo (controlled from dashboard)");
        sub.setTextColor(Color.parseColor("#7aa9c9"));
        sub.setTextSize(13);
        root.addView(sub);

        root.addView(label("Frames per second"));
        spFps = new Spinner(this);
        String[] fl = new String[FPS.length];
        for (int i = 0; i < FPS.length; i++) fl[i] = FPS[i] + " fps";
        spFps.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, fl));
        spFps.setSelection(prefs.getInt("fps", 2));
        root.addView(spFps);

        root.addView(label("Rotate picture (match how the phone is mounted)"));
        spRot = new Spinner(this);
        String[] rl = new String[ROT.length];
        for (int i = 0; i < ROT.length; i++) rl[i] = ROT[i] + " degrees";
        spRot.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, rl));
        spRot.setSelection(prefs.getInt("rot", 0));
        root.addView(spRot);

        tvQ = label("");
        root.addView(tvQ);
        sbQ = new SeekBar(this);
        sbQ.setMax(60);                                // 30..90
        sbQ.setProgress(prefs.getInt("q", 60) - 30);
        sbQ.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) { updateQ(); }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        root.addView(sbQ);
        updateQ();

        btn = new Button(this);
        btn.setTextSize(18);
        btn.setOnClickListener(v -> onToggle());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 160);
        lp.topMargin = 50;
        root.addView(btn, lp);

        tvStatus = new TextView(this);
        tvStatus.setTextColor(Color.WHITE);
        tvStatus.setTextSize(16);
        tvStatus.setGravity(Gravity.START);
        tvStatus.setPadding(0, 40, 0, 10);
        root.addView(tvStatus);

        tvAddr = new TextView(this);
        tvAddr.setTextColor(Color.parseColor("#4ee88a"));
        tvAddr.setTextSize(15);
        tvAddr.setTextIsSelectable(true);
        root.addView(tvAddr);

        TextView help = new TextView(this);
        help.setText("\nOpen one of the addresses above in a browser (or in the dashboard Video page).\n"
                + "For 4G use: install Tailscale on this phone and on the dashboard phone, then use the 100.x.x.x address.\n"
                + "Tip: set Battery -> 'Unrestricted' for this app so Android never stops it.");
        help.setTextColor(Color.parseColor("#7aa9c9"));
        help.setTextSize(12);
        root.addView(help);

        setContentView(sv);
        refresh();
    }

    private void updateQ() {
        tvQ.setText("JPEG quality: " + (sbQ.getProgress() + 30) + "  (higher = sharper, more data)");
    }

    private void onToggle() {
        if (StreamService.running) {
            userStopped = true;
            prefs.edit().putBoolean("want", false).apply();
            stopService(new Intent(this, StreamService.class));
            h.postDelayed(this::refresh, 300);
            return;
        }
        boolean needStore = Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED;
        if (needStore || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (needStore) {
                requestPermissions(new String[]{Manifest.permission.CAMERA,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
            } else if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(new String[]{Manifest.permission.CAMERA,
                        "android.permission.POST_NOTIFICATIONS"}, REQ_PERM);
            } else {
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERM);
            }
            return;
        }
        startStream();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_PERM && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startStream();
        }
    }

    private void startStream() {
        userStopped = false;
        prefs.edit()
                .putInt("fps", spFps.getSelectedItemPosition())
                .putInt("rot", spRot.getSelectedItemPosition())
                .putInt("q", sbQ.getProgress() + 30)
                .apply();
        Intent i = new Intent(this, StreamService.class);
        i.putExtra("fps", FPS[spFps.getSelectedItemPosition()]);
        i.putExtra("rot", ROT[spRot.getSelectedItemPosition()]);
        i.putExtra("q", sbQ.getProgress() + 30);
        i.putExtra("port", 8080);
        androidx.core.content.ContextCompat.startForegroundService(this, i);
        h.postDelayed(this::refresh, 500);
    }

    private void refresh() {
        boolean on = StreamService.running;
        btn.setText(on ? "STOP STREAMING" : "START STREAMING");
        btn.setBackgroundColor(Color.parseColor(on ? "#b3261e" : "#1565c0"));
        btn.setTextColor(Color.WHITE);
        spFps.setEnabled(!on);
        spRot.setEnabled(!on);
        sbQ.setEnabled(!on);
        tvStatus.setText(on
                ? (StreamService.recForUi ? "REC  |  " : "") + "STREAMING   |   viewers: " + StreamService.clientCountForUi
                + "   |   frames: " + StreamService.framesSent
                : "Stopped");
        tvAddr.setText(addresses());
    }

    private String addresses() {
        StringBuilder sb = new StringBuilder();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        sb.append("http://").append(ip).append(":8080/").append("   (").append(ni.getName()).append(")\n");
                    }
                }
            }
        } catch (Exception ignored) {}
        if (sb.length() == 0) sb.append("No network address found (check WiFi / mobile data / Tailscale)");
        return sb.toString();
    }

    @Override
    protected void onResume() {
        super.onResume();
        h.post(ticker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(ticker);
    }
}
