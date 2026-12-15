package com.thadinana.cam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.MediaStoreOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleService;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground service.
 *  - Camera (CameraX): ImageAnalysis (stream) + VideoCapture (recording) + ImageCapture (photos)
 *  - HTTP server (MJPEG stream + control API, CORS open):
 *      /stream            MJPEG
 *      /status            JSON status
 *      /rec/start /rec/stop
 *      /photo
 *      /torch/on /torch/off
 *      /cfg?rq=0..3&sq=0..3&auto=0|1     rq: 0=4K 1=1080p 2=720p 3=480p   sq: 0=480p 1=540p 2=720p 3=1080p
 */
public class StreamService extends LifecycleService {

    public static volatile boolean running = false;
    public static volatile int clientCountForUi = 0;
    public static volatile long framesSent = 0;
    public static volatile boolean recForUi = false;

    private static final String CHANNEL_ID = "thadinana_cam";
    private static final int[] SQ_H = {480, 540, 720, 1080};
    private static final Quality[] RQ = {Quality.UHD, Quality.FHD, Quality.HD, Quality.SD};
    private static final String[] RQ_NAME = {"4K", "1080p", "720p", "480p"};
    private static final long SEG_MS = 5L * 60L * 1000L;       // 5 minute recording segments

    // ---- settings
    private volatile int fps = 15, quality = 60, userRot = 0, port = 8080;
    private volatile int rqIdx = 0;          // requested record quality
    private volatile int rqActual = -1;      // quality really bound (-1 = none)
    private volatile int sqIdx = 2;          // stream quality chosen by user (max in auto mode)
    private volatile int sqActive = 2;       // stream quality currently used
    private volatile boolean autoQ = false;
    private volatile boolean torchOn = false;
    private volatile float zoom = 1f;
    private volatile int analysisH = 720;
    private volatile String lastErr = "";

    // ---- stream state
    private final Object lock = new Object();
    private byte[] frame = null;
    private long seq = 0;
    private final AtomicInteger clients = new AtomicInteger(0);
    private volatile double load = 0;       // EWMA of (socket write time / frame interval)
    private long lastTs = 0, lastAutoMs = 0, lastChange = 0;

    // ---- camera state
    private final Handler main = new Handler(Looper.getMainLooper());
    private ServerSocket serverSocket;
    private ExecutorService analysisExec;
    private ProcessCameraProvider cameraProvider;
    private Camera camera;
    private VideoCapture<Recorder> videoCapture;
    private ImageCapture imageCapture;
    private PowerManager.WakeLock wakeLock;
    private SharedPreferences prefs;

    // ---- recording state
    private Recording activeRecording;
    private volatile boolean recWanted = false;
    private volatile long recStartMs = 0;
    private volatile int segCount = 0;
    private volatile int photoCount = 0;

    // ================================================================ lifecycle
    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        super.onStartCommand(intent, flags, startId);
        prefs = getSharedPreferences("cam", MODE_PRIVATE);
        installCrashRelauncher(this);
        prefs.edit().putBoolean("want", true).apply();
        if (intent == null) {                       // restarted by Android after the process was killed
            int[] F = {5, 10, 15, 24, 30}, R = {0, 90, 180, 270};
            quality = prefs.getInt("q", 60);
            fps = F[clamp(prefs.getInt("fps", 2), 0, 4)];
            userRot = R[clamp(prefs.getInt("rot", 0), 0, 3)];
        }
        if (intent != null) {
            quality = intent.getIntExtra("q", quality);
            fps = Math.max(1, intent.getIntExtra("fps", fps));
            userRot = intent.getIntExtra("rot", userRot);
            port = intent.getIntExtra("port", port);
        }
        if (running) return START_STICKY;
        running = true;

        rqIdx = clamp(prefs.getInt("d_rq", 0), 0, 3);
        sqIdx = clamp(prefs.getInt("d_sq", 2), 0, 3);
        autoQ = prefs.getBoolean("d_auto", false);
        detOn = prefs.getBoolean("d_det", true);
        detRate = clamp(prefs.getInt("d_dr", 5), 1, 15);
        sqActive = sqIdx;
        analysisH = (sqIdx == 3) ? 1080 : 720;

        startAsForeground();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thadinanacam:stream");
        wakeLock.acquire();

        analysisExec = Executors.newSingleThreadExecutor();
        startDetector();
        startServer();
        startCamera();
        return START_STICKY;
    }

    private static boolean crashHandlerSet = false;

    /** If the app crashes while streaming is wanted, re-open it automatically after 10 s. */
    static synchronized void installCrashRelauncher(final android.content.Context ctx) {
        if (crashHandlerSet) return;
        crashHandlerSet = true;
        final android.content.Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                if (app.getSharedPreferences("cam", MODE_PRIVATE).getBoolean("want", false)) {
                    Intent i = new Intent(app, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    PendingIntent pi = PendingIntent.getActivity(app, 77, i,
                            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                    android.app.AlarmManager am = (android.app.AlarmManager) app.getSystemService(ALARM_SERVICE);
                    long at = System.currentTimeMillis() + 10000;
                    if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
                    else am.set(android.app.AlarmManager.RTC_WAKEUP, at, pi);
                }
            } catch (Throwable ignored) {}
            if (old != null) old.uncaughtException(t, e);
            else { android.os.Process.killProcess(android.os.Process.myPid()); System.exit(10); }
        });
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "Camera stream",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("ThadiNaNaCam running")
                .setContentText("Camera server on port " + port)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(1, n);
        }
    }

    // ================================================================ camera
    private void startCamera() {
        final ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                cameraProvider = future.get();
                bindAll();
            } catch (Exception e) {
                lastErr = "camera: " + e.getMessage();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private static int rotConst(int deg) {
        switch (deg) {
            case 90: return Surface.ROTATION_90;
            case 180: return Surface.ROTATION_180;
            case 270: return Surface.ROTATION_270;
            default: return Surface.ROTATION_0;
        }
    }

    private ImageAnalysis buildAnalysis(int h) {
        int w = h * 16 / 9;
        ResolutionSelector rs = new ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(new ResolutionStrategy(new Size(w, h),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build();
        ImageAnalysis a = new ImageAnalysis.Builder()
                .setResolutionSelector(rs)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build();
        a.setAnalyzer(analysisExec, this::analyze);
        return a;
    }

    /** MAIN THREAD. (Re)binds every camera use case. Any recording is ended first. */
    private void bindAll() {
        if (cameraProvider == null) return;
        recWanted = false;
        if (activeRecording != null) { try { activeRecording.stop(); } catch (Exception ignored) {} activeRecording = null; }
        recForUi = false;
        try { cameraProvider.unbindAll(); } catch (Exception ignored) {}
        camera = null; videoCapture = null; imageCapture = null; rqActual = -1;

        CameraInfo info = null;
        try {
            List<CameraInfo> infos = CameraSelector.DEFAULT_BACK_CAMERA.filter(cameraProvider.getAvailableCameraInfos());
            if (!infos.isEmpty()) info = infos.get(0);
        } catch (Exception ignored) {}

        int rotC = rotConst(userRot);
        for (int pass = 0; pass < 2; pass++) {                 // pass 0: with photo capture, pass 1: without
            for (int i = rqIdx; i < RQ.length; i++) {
                try {
                    if (info != null && !QualitySelector.isQualitySupported(info, RQ[i])) continue;
                    Recorder recorder = new Recorder.Builder()
                            .setQualitySelector(QualitySelector.from(RQ[i], FallbackStrategy.lowerQualityOrHigherThan(RQ[i])))
                            .build();
                    VideoCapture<Recorder> vc = VideoCapture.withOutput(recorder);
                    vc.setTargetRotation(rotC);
                    ImageAnalysis an = buildAnalysis(analysisH);
                    Camera cam;
                    ImageCapture ic = null;
                    if (pass == 0) {
                        ic = new ImageCapture.Builder()
                                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                                .build();
                        ic.setTargetRotation(rotC);
                        cam = cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, vc, an, ic);
                    } else {
                        cam = cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, vc, an);
                    }
                    camera = cam; videoCapture = vc; imageCapture = ic; rqActual = i;
                    lastErr = (pass == 1) ? "photo not available together with video on this phone" : "";
                    try { cam.getCameraControl().enableTorch(torchOn); } catch (Exception ignored) {}
                    try { cam.getCameraControl().setZoomRatio(zoom); } catch (Exception ignored) {}
                    return;
                } catch (Exception e) {
                    lastErr = "bind " + RQ_NAME[i] + ": " + e.getMessage();
                    try { cameraProvider.unbindAll(); } catch (Exception ignored) {}
                }
            }
        }
        // last resort: streaming only
        try {
            camera = cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, buildAnalysis(analysisH));
            lastErr = "recording not available (stream only)";
        } catch (Exception e) {
            lastErr = "camera bind failed: " + e.getMessage();
        }
    }

    private void bindAllSync() {
        final CountDownLatch l = new CountDownLatch(1);
        main.post(() -> { try { bindAll(); } finally { l.countDown(); } });
        try { l.await(8, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
    }

    // ================================================================ frames
    // ---- AI detection (people / vehicles / animals), runs a few times per second on its own thread
    private Detector detector;
    private ExecutorService detExec;
    private final java.util.concurrent.atomic.AtomicBoolean detBusy = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile java.util.List<Detector.Det> dets = new java.util.ArrayList<>();
    private volatile long detSeq = 0, detTimeMs = 0;
    private long detHandled = 0, lastDetMs = 0;
    private volatile boolean detOn = true;
    private volatile int detRate = 5;
    private volatile String trackLabel = null;
    private volatile float[] pendingTap = null;

    private static float iou(float ax, float ay, float aw, float ah, float bx, float by, float bw, float bh) {
        float x1 = Math.max(ax, bx), y1 = Math.max(ay, by), x2 = Math.min(ax + aw, bx + bw), y2 = Math.min(ay + ah, by + bh);
        float inter = Math.max(0, x2 - x1) * Math.max(0, y2 - y1);
        float uni = aw * ah + bw * bh - inter;
        return uni <= 0 ? 0 : inter / uni;
    }

    private void startDetector() {
        detExec = Executors.newSingleThreadExecutor();
        detExec.execute(() -> {
            detector = new Detector(getApplicationContext());
            if (!detector.ready) lastErr = detector.error;
        });
    }

    /** called from the camera thread: hand a small copy of the frame to the detector at the chosen rate */
    private void maybeDetect(Bitmap oriented, long now) {
        Detector d = detector;
        if (!detOn || d == null || !d.ready || detBusy.get()) return;
        if (now - lastDetMs < 1000L / Math.max(1, detRate)) return;
        lastDetMs = now;
        int w = 480, h = Math.max(8, Math.round(480f * oriented.getHeight() / oriented.getWidth()));
        final Bitmap in = Bitmap.createScaledBitmap(oriented, w, h, true).copy(Bitmap.Config.ARGB_8888, false);
        detBusy.set(true);
        detExec.execute(() -> {
            try {
                dets = d.detect(in);
                detTimeMs = System.currentTimeMillis();
                detSeq++;
            } finally {
                detBusy.set(false);
            }
        });
    }

    private void handleTap(float tx, float ty) {
        java.util.List<Detector.Det> L = dets;
        Detector.Det best = null; float bestA = 9f;
        for (Detector.Det d : L)
            if (tx >= d.x && tx <= d.x + d.w && ty >= d.y && ty <= d.y + d.h && d.w * d.h < bestA) { best = d; bestA = d.w * d.h; }
        if (best == null) {                                   // nothing under the finger: nearest centre
            float bd = 0.15f;
            for (Detector.Det d : L) {
                float dd = (float) Math.hypot(d.x + d.w / 2 - tx, d.y + d.h / 2 - ty);
                if (dd < bd) { bd = dd; best = d; }
            }
        }
        if (best == null) { lastErr = "no detected object there (draw a box instead)"; return; }
        trackLabel = best.label;
        pendingInit = new float[]{best.x, best.y, best.w, best.h};
    }

    /** use the AI boxes to keep the tracker on the right object */
    private void reconcileDetections(byte[] g, int gw, int gh) {
        if (detSeq == detHandled) return;
        detHandled = detSeq;
        if (System.currentTimeMillis() - detTimeMs > 1500) return;
        String lab = trackLabel;
        if (lab == null || tracker.state == Tracker.OFF) return;
        java.util.List<Detector.Det> L = dets;
        if (tracker.state == Tracker.LOST) {                  // look for the same kind of object again
            float bestSc = 0; Detector.Det bd = null;
            for (Detector.Det d : L) {
                if (!lab.equals(d.label)) continue;
                float sc = tracker.matchAt(g, gw, gh, d.x, d.y, d.w, d.h);
                if (tracker.state == Tracker.TRACKING) return;
                if (sc > bestSc) { bestSc = sc; bd = d; }
            }
        } else if (tracker.score < 0.7f) {                    // tracker is unsure -> trust a matching detection
            Detector.Det bd = null; float bi = 0.25f;
            for (Detector.Det d : L) {
                if (!lab.equals(d.label)) continue;
                float i = iou(tracker.nx, tracker.ny, tracker.nw, tracker.nh, d.x, d.y, d.w, d.h);
                if (i > bi) { bi = i; bd = d; }
            }
            if (bd != null) tracker.init(g, gw, gh, bd.x, bd.y, bd.w, bd.h);
        }
    }

    private void drawDetections(Bitmap bmp) {
        if (!detOn || System.currentTimeMillis() - detTimeMs > 1000) return;
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint pt = new android.graphics.Paint();
        pt.setStyle(android.graphics.Paint.Style.STROKE);
        pt.setStrokeWidth(Math.max(1.5f, bmp.getWidth() / 400f));
        pt.setTextSize(Math.max(12f, bmp.getWidth() / 50f));
        int W = bmp.getWidth(), H = bmp.getHeight();
        for (Detector.Det d : dets) {
            if (tracker.state != Tracker.OFF && iou(tracker.nx, tracker.ny, tracker.nw, tracker.nh, d.x, d.y, d.w, d.h) > 0.5f) continue;
            pt.setStyle(android.graphics.Paint.Style.STROKE);
            pt.setColor("person".equals(d.label) ? 0xFF29C5FF : (d.label.length() > 0 && isVehicle(d.label) ? 0xFFFFD54A : 0xFFFF9F43));
            c.drawRect(d.x * W, d.y * H, (d.x + d.w) * W, (d.y + d.h) * H, pt);
            pt.setStyle(android.graphics.Paint.Style.FILL);
            c.drawText(d.label.toUpperCase() + " " + Math.round(d.score * 100), d.x * W + 3, Math.max(pt.getTextSize(), d.y * H - 3), pt);
        }
    }

    private static boolean isVehicle(String l) {
        return l.equals("car") || l.equals("bus") || l.equals("truck") || l.equals("motorcycle") || l.equals("bicycle")
                || l.equals("train") || l.equals("boat") || l.equals("airplane");
    }

    // ---- object tracking (step 1: only follows + draws a box, never moves the drone)
    private final Tracker tracker = new Tracker();
    private volatile float[] pendingInit = null;
    private volatile boolean manualBox = false;
    private byte[] grayBuf = null;
    private static final int TRACK_W = 256;

    private void runTracker(Bitmap bmp) {
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        int gw = TRACK_W, gh = Math.max(8, Math.round(TRACK_W * (float) bh / bw));
        Bitmap small = Bitmap.createScaledBitmap(bmp, gw, gh, true);
        int[] px = new int[gw * gh];
        small.getPixels(px, 0, gw, 0, 0, gw, gh);
        if (small != bmp) small.recycle();
        if (grayBuf == null || grayBuf.length != gw * gh) grayBuf = new byte[gw * gh];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            grayBuf[i] = (byte) ((((c >> 16) & 255) * 77 + ((c >> 8) & 255) * 151 + (c & 255) * 28) >> 8);
        }
        float[] tp = pendingTap;
        if (tp != null) { pendingTap = null; handleTap(tp[0], tp[1]); }
        float[] p = pendingInit;
        if (p != null) {
            pendingInit = null;
            tracker.init(grayBuf, gw, gh, p[0], p[1], p[2], p[3]);
            if (trackLabel == null || manualBox) {               // drawn by hand: guess the class from the AI boxes
                manualBox = false; trackLabel = null; float bi = 0.5f;
                for (Detector.Det d : dets) {
                    float i = iou(p[0], p[1], p[2], p[3], d.x, d.y, d.w, d.h);
                    if (i > bi) { bi = i; trackLabel = d.label; }
                }
            }
        } else {
            tracker.update(grayBuf, gw, gh);
            reconcileDetections(grayBuf, gw, gh);
        }
    }

    private void drawTrackBox(Bitmap bmp) {
        int st = tracker.state;
        if (st == Tracker.OFF) return;
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint pt = new android.graphics.Paint();
        pt.setStyle(android.graphics.Paint.Style.STROKE);
        pt.setStrokeWidth(Math.max(2f, bmp.getWidth() / 200f));
        pt.setColor(st == Tracker.TRACKING ? 0xFF3DFF7A : 0xFFFF3B3B);
        float x = tracker.nx * bmp.getWidth(), y = tracker.ny * bmp.getHeight();
        float w = tracker.nw * bmp.getWidth(), h = tracker.nh * bmp.getHeight();
        c.drawRect(x, y, x + w, y + h, pt);
        pt.setStyle(android.graphics.Paint.Style.FILL);
        pt.setTextSize(Math.max(14f, bmp.getWidth() / 40f));
        c.drawText(st == Tracker.TRACKING ? "TRACK " + Math.round(tracker.score * 100) + "%" : "LOST", x, Math.max(pt.getTextSize(), y - 4), pt);
    }

    private void analyze(@NonNull ImageProxy image) {
        try {
            long now = System.currentTimeMillis();
            autoTick(now);
            if (now - lastTs < 1000L / fps) return;
            boolean tracking = tracker.state != Tracker.OFF || pendingInit != null || pendingTap != null;
            if (clients.get() == 0 && !tracking) return;         // nobody watching -> save battery
            lastTs = now;

            Bitmap bmp = image.toBitmap();
            int rot = (image.getImageInfo().getRotationDegrees() + userRot) % 360;
            if (rot != 0) {
                Matrix m = new Matrix();
                m.postRotate(rot);
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            }
            if (clients.get() > 0 || tracking) maybeDetect(bmp, now);
            if (tracking) runTracker(bmp);
            if (clients.get() == 0) return;

            int bw = bmp.getWidth(), bh = bmp.getHeight();
            int shortSide = SQ_H[sqActive];
            int ss = Math.min(bw, bh);
            if (ss > shortSide) {
                float scale = (float) shortSide / ss;
                bmp = Bitmap.createScaledBitmap(bmp, Math.round(bw * scale), Math.round(bh * scale), true);
            }
            if (tracker.state != Tracker.OFF || (detOn && !dets.isEmpty())) {
                if (!bmp.isMutable()) bmp = bmp.copy(Bitmap.Config.ARGB_8888, true);
                drawDetections(bmp);
                drawTrackBox(bmp);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(96 * 1024);
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            synchronized (lock) {
                frame = bos.toByteArray();
                seq++;
                lock.notifyAll();
            }
        } catch (Exception ignored) {
        } finally {
            image.close();
        }
    }

    /** once per second: adapt stream quality to the measured network speed */
    private void autoTick(long now) {
        if (now - lastAutoMs < 1000) return;
        lastAutoMs = now;
        if (!autoQ) { sqActive = sqIdx; return; }
        if (sqActive > sqIdx) sqActive = sqIdx;
        if (clients.get() == 0) return;
        if (load > 0.9 && sqActive > 0) {
            sqActive--; lastChange = now; load = 0.5;
        } else if (load < 0.35 && sqActive < sqIdx && now - lastChange > 8000) {
            sqActive++; lastChange = now;
        }
    }

    // ================================================================ recording
    private void startRec() {                        // MAIN THREAD
        if (videoCapture == null) { lastErr = "recording not available"; return; }
        if (activeRecording != null) return;
        recWanted = true;
        recStartMs = System.currentTimeMillis();
        segCount = 0;
        startSegment();
    }

    private void startSegment() {                    // MAIN THREAD
        try {
            String name = "ThadiNaNaCam_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            Recorder rec = videoCapture.getOutput();
            PendingRecording pr;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/ThadiNaNaCam");
                MediaStoreOutputOptions o = new MediaStoreOutputOptions.Builder(
                        getContentResolver(), MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                        .setContentValues(cv)
                        .setDurationLimitMillis(SEG_MS)
                        .build();
                pr = rec.prepareRecording(this, o);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ThadiNaNaCam");
                dir.mkdirs();
                FileOutputOptions o = new FileOutputOptions.Builder(new File(dir, name + ".mp4"))
                        .setDurationLimitMillis(SEG_MS)
                        .build();
                pr = rec.prepareRecording(this, o);
            }
            activeRecording = pr.start(ContextCompat.getMainExecutor(this), this::onRecEvent);
            segCount++;
            recForUi = true;
        } catch (Exception e) {
            lastErr = "rec: " + e.getMessage();
            recWanted = false;
            activeRecording = null;
            recForUi = false;
        }
    }

    private void onRecEvent(VideoRecordEvent e) {    // MAIN THREAD
        if (e instanceof VideoRecordEvent.Finalize) {
            VideoRecordEvent.Finalize f = (VideoRecordEvent.Finalize) e;
            activeRecording = null;
            int err = f.getError();
            boolean fine = err == VideoRecordEvent.Finalize.ERROR_NONE
                    || err == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
                    || err == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED;
            if (!fine) {
                lastErr = "recording stopped, error " + err;
                recWanted = false;
            }
            if (recWanted) startSegment(); else recForUi = false;
        }
    }

    private void stopRec() {                         // MAIN THREAD
        recWanted = false;
        if (activeRecording != null) {
            try { activeRecording.stop(); } catch (Exception ignored) {}
        } else {
            recForUi = false;
        }
    }

    // ================================================================ photo / torch
    private String takePhoto() {
        final ImageCapture ic = imageCapture;
        if (ic == null) return "{\"ok\":false,\"err\":\"photo not available in this mode\"}";
        final CountDownLatch l = new CountDownLatch(1);
        final String[] res = {"{\"ok\":false,\"err\":\"timeout\"}"};
        main.post(() -> {
            try {
                String name = "ThadiNaNaCam_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                ImageCapture.OutputFileOptions o;
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/ThadiNaNaCam");
                    o = new ImageCapture.OutputFileOptions.Builder(getContentResolver(),
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv).build();
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ThadiNaNaCam");
                    dir.mkdirs();
                    o = new ImageCapture.OutputFileOptions.Builder(new File(dir, name + ".jpg")).build();
                }
                ic.takePicture(o, ContextCompat.getMainExecutor(this), new ImageCapture.OnImageSavedCallback() {
                    @Override
                    public void onImageSaved(@NonNull ImageCapture.OutputFileResults r) {
                        photoCount++;
                        res[0] = "{\"ok\":true,\"photos\":" + photoCount + "}";
                        l.countDown();
                    }
                    @Override
                    public void onError(@NonNull ImageCaptureException ex) {
                        res[0] = "{\"ok\":false,\"err\":\"" + esc(ex.getMessage()) + "\"}";
                        l.countDown();
                    }
                });
            } catch (Exception ex) {
                res[0] = "{\"ok\":false,\"err\":\"" + esc(ex.getMessage()) + "\"}";
                l.countDown();
            }
        });
        try { l.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return res[0];
    }

    private void setZoom(String r) {
        try {
            float v = Float.parseFloat(r);
            final float max = maxZoom();
            v = Math.max(1f, Math.min(max, v));
            zoom = v;
            final float fv = v;
            main.post(() -> { try { if (camera != null) camera.getCameraControl().setZoomRatio(fv); } catch (Exception ignored) {} });
        } catch (Exception ignored) {}
    }

    private float maxZoom() {
        try {
            Camera c = camera;
            if (c != null && c.getCameraInfo().getZoomState().getValue() != null)
                return c.getCameraInfo().getZoomState().getValue().getMaxZoomRatio();
        } catch (Exception ignored) {}
        return 4f;
    }

    private void setTorch(final boolean on) {
        torchOn = on;
        main.post(() -> {
            try { if (camera != null) camera.getCameraControl().enableTorch(on); } catch (Exception ignored) {}
        });
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "/").replace("\"", "'").replace("\n", " ").replace("\r", " ");
    }

    // ================================================================ config
    private String applyCfg(String query) {
        String rq = param(query, "rq"), sq = param(query, "sq"), au = param(query, "auto");
        String dtp = param(query, "det"), drp = param(query, "dr");
        String note = "";
        try {
            if (dtp != null) { detOn = dtp.equals("1"); prefs.edit().putBoolean("d_det", detOn).apply(); }
            if (drp != null) { detRate = clamp(Integer.parseInt(drp), 1, 15); prefs.edit().putInt("d_dr", detRate).apply(); }
            if (au != null) {
                autoQ = au.equals("1");
                prefs.edit().putBoolean("d_auto", autoQ).apply();
                if (!autoQ) sqActive = sqIdx;
            }
            if (sq != null) {
                int v = clamp(Integer.parseInt(sq), 0, 3);
                boolean needRebind = ((v == 3) != (analysisH == 1080));
                if (needRebind && activeRecording != null) {
                    note = "Stop REC first to change 1080p stream";
                } else {
                    sqIdx = v;
                    if (!autoQ || sqActive > v) sqActive = v;
                    prefs.edit().putInt("d_sq", v).apply();
                    if (needRebind) { analysisH = (v == 3) ? 1080 : 720; bindAllSync(); }
                }
            }
            if (rq != null) {
                int v = clamp(Integer.parseInt(rq), 0, 3);
                if (activeRecording != null) {
                    note = "Stop REC first to change record quality";
                } else if (v != rqIdx) {
                    rqIdx = v;
                    prefs.edit().putInt("d_rq", v).apply();
                    bindAllSync();
                }
            }
        } catch (Exception e) {
            note = "bad value";
        }
        if (!note.isEmpty()) lastErr = note;
        return statusJson();
    }

    private static String param(String q, String key) {
        if (q == null) return null;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0 && kv.substring(0, i).equals(key)) return kv.substring(i + 1);
        }
        return null;
    }

    private String statusJson() {
        long now = System.currentTimeMillis();
        long free = 0;
        try { free = Environment.getExternalStorageDirectory().getUsableSpace() / (1024 * 1024); } catch (Exception ignored) {}
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ok\":true");
        sb.append(",\"rec\":").append(activeRecording != null);
        sb.append(",\"recSec\":").append(activeRecording != null ? (now - recStartMs) / 1000 : 0);
        sb.append(",\"segments\":").append(segCount);
        sb.append(",\"photos\":").append(photoCount);
        sb.append(",\"rq\":").append(rqIdx);
        sb.append(",\"rqActual\":").append(rqActual);
        sb.append(",\"rqName\":\"").append(rqActual >= 0 ? RQ_NAME[rqActual] : "none").append("\"");
        sb.append(",\"sq\":").append(sqIdx);
        sb.append(",\"sqActive\":").append(sqActive);
        sb.append(",\"auto\":").append(autoQ);
        sb.append(",\"zoom\":").append(String.format(Locale.US, "%.1f", zoom));
        sb.append(",\"zoomMax\":").append(String.format(Locale.US, "%.1f", Math.min(10f, maxZoom())));
        sb.append(",\"track\":{\"state\":").append(pendingInit != null ? 3 : tracker.state)
          .append(",\"score\":").append(String.format(Locale.US, "%.2f", tracker.score))
          .append(",\"x\":").append(String.format(Locale.US, "%.3f", tracker.nx))
          .append(",\"y\":").append(String.format(Locale.US, "%.3f", tracker.ny))
          .append(",\"w\":").append(String.format(Locale.US, "%.3f", tracker.nw))
          .append(",\"h\":").append(String.format(Locale.US, "%.3f", tracker.nh)).append("}");
        sb.append(",\"det\":{\"on\":").append(detOn).append(",\"rate\":").append(detRate)
          .append(",\"ready\":").append(detector != null && detector.ready)
          .append(",\"n\":").append(dets.size())
          .append(",\"label\":\"").append(trackLabel == null ? "" : trackLabel).append("\"}");
        sb.append(",\"torch\":").append(torchOn);
        sb.append(",\"canPhoto\":").append(imageCapture != null);
        sb.append(",\"canRec\":").append(videoCapture != null);
        sb.append(",\"viewers\":").append(clients.get());
        sb.append(",\"freeMB\":").append(free);
        sb.append(",\"err\":\"").append(esc(lastErr)).append("\"");
        sb.append("}");
        return sb.toString();
    }

    // ================================================================ http server
    private void startServer() {
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(port);
                while (running) {
                    final Socket s = serverSocket.accept();
                    new Thread(() -> handleClient(s)).start();
                }
            } catch (IOException e) {
                // closed on stop
            }
        }).start();
    }

    private static final String CORS = "Access-Control-Allow-Origin: *\r\n"
            + "Access-Control-Allow-Private-Network: true\r\n"
            + "Access-Control-Allow-Methods: GET, OPTIONS\r\n";

    private void sendJson(OutputStream out, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + b.length
                + "\r\nCache-Control: no-store\r\n" + CORS + "Connection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private void handleClient(Socket s) {
        boolean counted = false;
        try {
            s.setTcpNoDelay(true);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String req = in.readLine();
            if (req == null) { s.close(); return; }
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) { /* skip headers */ }
            String[] parts = req.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String path = parts.length >= 2 ? parts[1] : "/";
            String query = "";
            int qi = path.indexOf('?');
            if (qi >= 0) { query = path.substring(qi + 1); path = path.substring(0, qi); }
            OutputStream out = s.getOutputStream();

            if (method.equals("OPTIONS")) {
                out.write(("HTTP/1.1 204 No Content\r\n" + CORS + "Access-Control-Allow-Headers: *\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } else if (path.equals("/status")) {
                sendJson(out, statusJson());
            } else if (path.equals("/rec/start")) {
                main.post(this::startRec);
                Thread.sleep(700);
                sendJson(out, statusJson());
            } else if (path.equals("/rec/stop")) {
                main.post(this::stopRec);
                Thread.sleep(700);
                sendJson(out, statusJson());
            } else if (path.equals("/photo")) {
                sendJson(out, takePhoto());
            } else if (path.equals("/torch/on") || path.equals("/torch/off")) {
                setTorch(path.endsWith("on"));
                sendJson(out, statusJson());
            } else if (path.equals("/track/start")) {
                try {
                    float x = Float.parseFloat(param(query, "x")), y = Float.parseFloat(param(query, "y"));
                    float w = Float.parseFloat(param(query, "w")), h = Float.parseFloat(param(query, "h"));
                    if (w >= 0.02f && h >= 0.02f && x >= 0 && y >= 0 && x + w <= 1.001f && y + h <= 1.001f) {
                        manualBox = true; trackLabel = null;
                        pendingInit = new float[]{x, y, w, h};
                    } else lastErr = "track: box too small";
                } catch (Exception e) { lastErr = "track: bad box"; }
                sendJson(out, statusJson());
            } else if (path.equals("/track/tap")) {
                try {
                    pendingTap = new float[]{Float.parseFloat(param(query, "x")), Float.parseFloat(param(query, "y"))};
                } catch (Exception e) { lastErr = "track: bad tap"; }
                Thread.sleep(500);
                sendJson(out, statusJson());
            } else if (path.equals("/track/stop")) {
                pendingInit = null; pendingTap = null; trackLabel = null; tracker.stop();
                sendJson(out, statusJson());
            } else if (path.equals("/zoom")) {
                setZoom(param(query, "r"));
                sendJson(out, statusJson());
            } else if (path.equals("/cfg")) {
                sendJson(out, applyCfg(query));
            } else if (path.startsWith("/stream") || path.startsWith("/video")) {
                clients.incrementAndGet();
                counted = true;
                clientCountForUi = clients.get();
                out.write(("HTTP/1.1 200 OK\r\n"
                        + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                        + "Cache-Control: no-cache, no-store\r\n" + CORS
                        + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                long last = -1;
                while (running && !s.isClosed()) {
                    byte[] f;
                    synchronized (lock) {
                        while (seq == last && running) lock.wait(2000);
                        if (!running) break;
                        f = frame;
                        last = seq;
                    }
                    if (f == null) continue;
                    long t0 = System.nanoTime();
                    out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                            + f.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(f);
                    out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    double ms = (System.nanoTime() - t0) / 1e6;
                    double interval = 1000.0 / fps;
                    load = 0.8 * load + 0.2 * (ms / interval);
                    framesSent++;
                }
            } else if (path.startsWith("/snapshot")) {
                clients.incrementAndGet();
                counted = true;
                byte[] f;
                synchronized (lock) {
                    long start = seq;
                    long end = System.currentTimeMillis() + 3000;
                    while (seq == start && System.currentTimeMillis() < end) lock.wait(300);
                    f = frame;
                }
                if (f == null) {
                    out.write("HTTP/1.1 503 No frame\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                } else {
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + f.length
                            + "\r\n" + CORS + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(f);
                }
                out.flush();
            } else {
                String html = "<!doctype html><html><head><meta name=viewport content='width=device-width,initial-scale=1'>"
                        + "<title>ThadiNaNaCam</title></head>"
                        + "<body style='margin:0;background:#000;color:#9fe7ff;font-family:sans-serif'>"
                        + "<img src='/stream' style='width:100%;height:auto;display:block'>"
                        + "</body></html>";
                byte[] b = html.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + b.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(b);
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            if (counted) {
                clients.decrementAndGet();
                clientCountForUi = clients.get();
            }
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    // ================================================================ stop
    @Override
    public void onDestroy() {
        running = false;
        clientCountForUi = 0;
        recWanted = false;
        recForUi = false;
        synchronized (lock) { lock.notifyAll(); }
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        try { if (activeRecording != null) activeRecording.stop(); } catch (Exception ignored) {}
        try { if (camera != null) camera.getCameraControl().enableTorch(false); } catch (Exception ignored) {}
        try { if (cameraProvider != null) cameraProvider.unbindAll(); } catch (Exception ignored) {}
        if (analysisExec != null) analysisExec.shutdownNow();
        if (detExec != null) detExec.shutdownNow();
        try { if (detector != null) detector.close(); } catch (Throwable ignored) {}
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(@NonNull Intent intent) {
        super.onBind(intent);
        return null;
    }
}
